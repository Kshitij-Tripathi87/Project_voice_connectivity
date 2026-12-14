// Authenticated TLS transport server (Day 2, step 3).
//
// One JSON frame per line over TLS 1.3. The PC presents a self-signed
// certificate whose SHA-256 fingerprint the phone pins at pairing time.
// Every non-pairing frame must carry a valid HMAC (see auth.go), a fresh
// timestamp, and a strictly increasing per-device sequence number.
// Authenticated dispatch goes to the same Worker used by the stdio harness,
// with PC-owned grants enforced — authentication never widens authority.
package pc

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const (
	maxFrameBytes   = 1 << 20
	frameTSWindow   = 5 * time.Minute
	frameIOTimeout  = 30 * time.Second
	transferTimeout = 10 * time.Minute
)

// Frame is one authenticated request from the phone.
type Frame struct {
	V        int             `json:"v"`
	DeviceID string          `json:"device_id"`
	Seq      int64           `json:"seq"`
	Nonce    string          `json:"nonce"`
	TS       int64           `json:"ts"`
	Op       string          `json:"op"`
	Body     json.RawMessage `json:"body"`
	Mac      string          `json:"mac"`
}

// Response is one reply frame.
type Response struct {
	OK    bool            `json:"ok"`
	Body  json.RawMessage `json:"body,omitempty"`
	Error string          `json:"error,omitempty"`
}

// LoadOrCreateTLSConfig loads the PC's TLS cert/key from the state dir,
// generating a self-signed pair on first use. Returns the config and the
// certificate fingerprint to display/pin.
func LoadOrCreateTLSConfig(stateDir string) (*tls.Config, string, error) {
	certPath := filepath.Join(stateDir, "tls-cert.pem")
	keyPath := filepath.Join(stateDir, "tls-key.pem")
	if _, err := os.Stat(certPath); err == nil {
		pair, err := tls.LoadX509KeyPair(certPath, keyPath)
		if err != nil {
			return nil, "", err
		}
		leaf, err := x509.ParseCertificate(pair.Certificate[0])
		if err != nil {
			return nil, "", err
		}
		return &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12}, CertFingerprint(leaf.Raw), nil
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, "", err
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if err != nil {
		return nil, "", err
	}
	template := &x509.Certificate{
		SerialNumber: serial,
		Subject:      pkix.Name{Organization: []string{"Vanessa PC"}, CommonName: "vanessa-pc"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(10 * 365 * 24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		DNSNames:     []string{"localhost", "vanessa-pc"},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		return nil, "", err
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return nil, "", err
	}
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	if err := os.MkdirAll(stateDir, dirMode); err != nil {
		return nil, "", err
	}
	if err := os.WriteFile(certPath, certPEM, 0o644); err != nil {
		return nil, "", err
	}
	if err := os.WriteFile(keyPath, keyPEM, fileMode); err != nil {
		return nil, "", err
	}
	pair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		return nil, "", err
	}
	return &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12}, CertFingerprint(der), nil
}

// Server serves authenticated frames to the Worker and, when configured, to
// the inference gateway.
type Server struct {
	worker      *Worker
	store       *DeviceStore
	fingerprint string
	inference   *InferenceGateway // nil disables the chat op
	now         func() time.Time
}

// NewServer builds a transport server. now is injectable for tests.
func NewServer(worker *Worker, store *DeviceStore, fingerprint string) *Server {
	return &Server{worker: worker, store: store, fingerprint: fingerprint, now: time.Now}
}

// WithInference attaches the PC inference gateway, enabling the "chat" op.
func (s *Server) WithInference(g *InferenceGateway) *Server {
	s.inference = g
	return s
}

// ServeTLS listens on addr until the listener errors (tests close it).
func (s *Server) ServeTLS(addr string, tlsConfig *tls.Config) error {
	ln, err := tls.Listen("tcp", addr, tlsConfig)
	if err != nil {
		return err
	}
	return s.ServeListener(ln)
}

// ServeListener serves on an existing listener (used by tests with port 0).
func (s *Server) ServeListener(ln net.Listener) error {
	for {
		conn, err := ln.Accept()
		if err != nil {
			return err
		}
		go s.handleConn(conn)
	}
}

func (s *Server) handleConn(conn net.Conn) {
	defer conn.Close()
	reader := bufio.NewReaderSize(conn, 64*1024)
	for {
		_ = conn.SetReadDeadline(time.Now().Add(frameIOTimeout))
		line, err := reader.ReadBytes('\n')
		if err != nil {
			return
		}
		if len(bytes.TrimSpace(line)) == 0 {
			continue
		}
		resp := s.handleFrame(bytes.TrimSpace(line))
		out, mErr := json.Marshal(resp)
		if mErr != nil {
			return
		}
		_ = conn.SetWriteDeadline(time.Now().Add(frameIOTimeout))
		if _, err := conn.Write(append(out, '\n')); err != nil {
			return
		}
	}
}

func errorResponse(msg string) Response { return Response{OK: false, Error: msg} }

func (s *Server) handleFrame(line []byte) Response {
	dec := json.NewDecoder(bytes.NewReader(line))
	dec.DisallowUnknownFields()
	var frame Frame
	if err := dec.Decode(&frame); err != nil {
		return errorResponse("bad frame: " + err.Error())
	}
	if frame.V != 1 {
		return errorResponse("unsupported frame version")
	}
	if frame.Op == "pair" {
		return s.handlePair(&frame)
	}
	return s.handleAuthenticated(&frame)
}

func (s *Server) handlePair(frame *Frame) Response {
	var body struct {
		DeviceID string `json:"device_id"`
		Name     string `json:"name"`
		Code     string `json:"code"`
	}
	if err := json.Unmarshal(frame.Body, &body); err != nil {
		return errorResponse("pair: bad body")
	}
	if body.DeviceID == "" || body.Code == "" {
		return errorResponse("pair: device_id and code required")
	}
	token, err := s.store.CompletePairing(body.DeviceID, body.Name, body.Code, s.now())
	if err != nil {
		return errorResponse("pairing failed: " + err.Error())
	}
	raw, _ := json.Marshal(map[string]any{
		"device_token": token,
		"fingerprint":  s.fingerprint,
	})
	return Response{OK: true, Body: raw}
}

func (s *Server) handleAuthenticated(frame *Frame) Response {
	key, ok := s.store.HMACKey(frame.DeviceID)
	if !ok {
		return errorResponse("unauthorized device")
	}
	now := s.now()
	tsTime := time.Unix(frame.TS, 0)
	if tsTime.Before(now.Add(-frameTSWindow)) || tsTime.After(now.Add(frameTSWindow)) {
		return errorResponse("stale frame timestamp")
	}
	expected := FrameMAC(key, frame.DeviceID, frame.Seq, frame.Nonce, frame.TS, frame.Op, frame.Body)
	if subtle.ConstantTimeCompare([]byte(expected), []byte(strings.ToLower(frame.Mac))) != 1 {
		return errorResponse("bad frame MAC")
	}
	if err := s.store.AdvanceSeq(frame.DeviceID, frame.Seq); err != nil {
		return errorResponse("replay rejected: " + err.Error())
	}
	return s.dispatch(frame)
}

func (s *Server) dispatch(frame *Frame) Response {
	switch frame.Op {
	case "accept":
		var body struct {
			Envelope json.RawMessage `json:"envelope"`
		}
		if err := json.Unmarshal(frame.Body, &body); err != nil || len(body.Envelope) == 0 {
			return errorResponse("accept: envelope required")
		}
		isNew, err := s.worker.Accept(body.Envelope, s.now())
		if err != nil {
			return Response{OK: true, Body: mustJSON(map[string]any{"accepted": false, "error": err.Error()})}
		}
		return Response{OK: true, Body: mustJSON(map[string]any{"accepted": true, "new": isNew})}
	case "search":
		var body struct {
			TaskID  string `json:"task_id"`
			Pattern string `json:"pattern"`
		}
		if err := json.Unmarshal(frame.Body, &body); err != nil {
			return errorResponse("search: bad body")
		}
		cands, err := s.worker.Search(body.TaskID, body.Pattern)
		if err != nil {
			return errorResponse("search: " + err.Error())
		}
		if cands == nil {
			cands = []Candidate{}
		}
		return Response{OK: true, Body: mustJSON(map[string]any{"candidates": cands})}
	case "transfer":
		var body struct {
			TaskID   string          `json:"task_id"`
			Transfer *TransferRequest `json:"transfer"`
		}
		if err := json.Unmarshal(frame.Body, &body); err != nil || body.Transfer == nil {
			return errorResponse("transfer: bad body")
		}
		res := s.worker.Transfer(*body.Transfer)
		return Response{OK: true, Body: mustJSON(map[string]any{"result": res})}
	case "has":
		var body struct {
			TaskID string `json:"task_id"`
		}
		if err := json.Unmarshal(frame.Body, &body); err != nil {
			return errorResponse("has: bad body")
		}
		return Response{OK: true, Body: mustJSON(map[string]any{"has": s.worker.Has(body.TaskID)})}
	case "chat":
		return s.handleChat(frame.Body)
	default:
		return errorResponse("unknown op " + frame.Op)
	}
}

// handleChat is the narrow inference operation: strict schema first, then the
// gateway's consent/budget/quota checks. Errors are already redacted by the
// gateway and never contain credentials.
func (s *Server) handleChat(body json.RawMessage) Response {
	if s.inference == nil {
		return errorResponse("chat: inference is not configured on this PC")
	}
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	var req GatewayRequest
	if err := dec.Decode(&req); err != nil {
		return errorResponse("chat: bad request: " + err.Error())
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(req.DeadlineMS)*time.Millisecond+time.Second)
	defer cancel()
	resp, err := s.inference.Complete(ctx, &req)
	if err != nil {
		return errorResponse("chat: " + err.Error())
	}
	return Response{OK: true, Body: mustJSON(resp)}
}

func mustJSON(v any) json.RawMessage {
	raw, _ := json.Marshal(v)
	return raw
}
