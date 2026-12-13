// Pairing and trusted-device store (Day 2, step 2).
//
// The PC operator starts pairing, which mints a one-time 6-digit code
// (valid 5 minutes, stored only as a hash). The phone presents
// (device_id, code) over the TLS channel; the PC consumes the code and
// issues a random per-device token. Only the token's SHA-256 is stored.
// Revocation and the monotonic per-device sequence counter (replay
// protection) live here too, persisted atomically with 0600 permissions.
package pc

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"sync"
	"time"
)

const pairingCodeTTL = 5 * time.Minute

type deviceRecord struct {
	DeviceID  string    `json:"device_id"`
	Name      string    `json:"name"`
	TokenEnc  string    `json:"token_enc"` // AES-GCM(base64 nonce||ct) under the PC master key
	CreatedAt time.Time `json:"created_at"`
	Revoked   bool      `json:"revoked"`
	LastSeq   int64     `json:"last_seq"`
}

type pairingRecord struct {
	CodeHash  string    `json:"code_hash"`
	ExpiresAt time.Time `json:"expires_at"`
	Used      bool      `json:"used"`
}

type deviceStoreFile struct {
	Devices map[string]*deviceRecord `json:"devices"`
	Pairing *pairingRecord           `json:"pairing,omitempty"`
}

// DeviceStore persists trusted devices and the active pairing session.
// Device tokens are needed server-side to verify frame HMACs, so they are
// stored AES-GCM-encrypted under a per-PC master key (master.key, 0600) in
// the same owner-only state directory — never in plaintext.
type DeviceStore struct {
	mu        sync.Mutex
	path      string
	masterKey [32]byte
	data      deviceStoreFile
	modTime   time.Time
}

// OpenDeviceStore opens (creating if needed) the store in dir.
func OpenDeviceStore(dir string) (*DeviceStore, error) {
	if err := os.MkdirAll(dir, dirMode); err != nil {
		return nil, err
	}
	s := &DeviceStore{path: filepath.Join(dir, "devices.json")}
	keyPath := filepath.Join(dir, "master.key")
	rawKey, err := os.ReadFile(keyPath)
	switch {
	case err == nil:
		if len(rawKey) != 32 {
			return nil, fmt.Errorf("device store master key has wrong length")
		}
		copy(s.masterKey[:], rawKey)
	case os.IsNotExist(err):
		if _, err := rand.Read(s.masterKey[:]); err != nil {
			return nil, err
		}
		if err := os.WriteFile(keyPath, s.masterKey[:], fileMode); err != nil {
			return nil, err
		}
	default:
		return nil, err
	}
	s.data.Devices = map[string]*deviceRecord{}
	raw, err := os.ReadFile(s.path)
	if err == nil {
		if err := json.Unmarshal(raw, &s.data); err != nil {
			return nil, fmt.Errorf("device store corrupt: %w", err)
		}
		if s.data.Devices == nil {
			s.data.Devices = map[string]*deviceRecord{}
		}
		if info, err := os.Stat(s.path); err == nil {
			s.modTime = info.ModTime()
		}
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	return s, nil
}

// reloadIfChangedLocked re-reads the store file when another process (the
// vanessa-pc -paircode/-revoke CLI) has updated it since we last loaded.
// The in-memory copy stays authoritative for our own writes because
// saveLocked refreshes modTime.
func (s *DeviceStore) reloadIfChangedLocked() {
	info, err := os.Stat(s.path)
	if err != nil {
		return
	}
	if info.ModTime().Equal(s.modTime) {
		return
	}
	raw, err := os.ReadFile(s.path)
	if err != nil {
		return
	}
	var fresh deviceStoreFile
	if err := json.Unmarshal(raw, &fresh); err != nil {
		return
	}
	if fresh.Devices == nil {
		fresh.Devices = map[string]*deviceRecord{}
	}
	s.data = fresh
	s.modTime = info.ModTime()
}

func (s *DeviceStore) saveLocked() error {
	data, err := json.MarshalIndent(s.data, "", "  ")
	if err != nil {
		return err
	}
	if err := atomicWrite(s.path+".tmp", s.path, data); err != nil {
		return err
	}
	if info, err := os.Stat(s.path); err == nil {
		s.modTime = info.ModTime()
	}
	return nil
}

func hashHex(v string) string {
	sum := sha256.Sum256([]byte(v))
	return hex.EncodeToString(sum[:])
}

// StartPairing mints a new one-time code, invalidating any previous one.
func (s *DeviceStore) StartPairing(now time.Time) (string, error) {
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		return "", err
	}
	code := fmt.Sprintf("%06d", n.Int64())
	s.mu.Lock()
	defer s.mu.Unlock()
	s.reloadIfChangedLocked()
	s.data.Pairing = &pairingRecord{
		CodeHash:  hashHex(code),
		ExpiresAt: now.Add(pairingCodeTTL),
		Used:      false,
	}
	if err := s.saveLocked(); err != nil {
		return "", err
	}
	return code, nil
}

// CompletePairing consumes a valid code and issues a device token.
// Re-pairing an existing device rotates its token and resets its sequence
// counter (the phone resets its own counter on pairing too).
func (s *DeviceStore) CompletePairing(deviceID, name, code string, now time.Time) (string, error) {
	if deviceID == "" {
		return "", fmt.Errorf("pairing requires a device_id")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.reloadIfChangedLocked()
	p := s.data.Pairing
	if p == nil || p.Used {
		return "", fmt.Errorf("no active pairing session")
	}
	if now.After(p.ExpiresAt) {
		return "", fmt.Errorf("pairing code expired")
	}
	if subtle.ConstantTimeCompare([]byte(hashHex(code)), []byte(p.CodeHash)) != 1 {
		return "", fmt.Errorf("invalid pairing code")
	}
	p.Used = true

	tokenBytes := make([]byte, 32)
	if _, err := rand.Read(tokenBytes); err != nil {
		return "", err
	}
	token := hex.EncodeToString(tokenBytes)
	rec, exists := s.data.Devices[deviceID]
	if !exists {
		rec = &deviceRecord{DeviceID: deviceID, CreatedAt: now}
		s.data.Devices[deviceID] = rec
	}
	enc, err := s.encryptToken(token)
	if err != nil {
		return "", err
	}
	rec.TokenEnc = enc
	rec.Revoked = false
	rec.LastSeq = 0
	if name != "" {
		rec.Name = name
	}
	if err := s.saveLocked(); err != nil {
		return "", err
	}
	return token, nil
}

func (s *DeviceStore) encryptToken(token string) (string, error) {
	block, err := aes.NewCipher(s.masterKey[:])
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	ct := gcm.Seal(nonce, nonce, []byte(token), nil)
	return base64.StdEncoding.EncodeToString(ct), nil
}

func (s *DeviceStore) decryptToken(enc string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(enc)
	if err != nil {
		return "", err
	}
	block, err := aes.NewCipher(s.masterKey[:])
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	if len(raw) < gcm.NonceSize() {
		return "", fmt.Errorf("stored token too short")
	}
	plain, err := gcm.Open(nil, raw[:gcm.NonceSize()], raw[gcm.NonceSize():], nil)
	if err != nil {
		return "", err
	}
	return string(plain), nil
}

// VerifyToken reports whether token is current for a non-revoked device.
func (s *DeviceStore) VerifyToken(deviceID, token string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.reloadIfChangedLocked()
	rec, ok := s.data.Devices[deviceID]
	if !ok || rec.Revoked {
		return false
	}
	stored, err := s.decryptToken(rec.TokenEnc)
	if err != nil {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(stored), []byte(token)) == 1
}

// HMACKey returns the raw device token bytes used as the frame MAC key.
func (s *DeviceStore) HMACKey(deviceID string) ([]byte, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.reloadIfChangedLocked()
	rec, ok := s.data.Devices[deviceID]
	if !ok || rec.Revoked {
		return nil, false
	}
	stored, err := s.decryptToken(rec.TokenEnc)
	if err != nil {
		return nil, false
	}
	key, err := hex.DecodeString(stored)
	if err != nil {
		return nil, false
	}
	return key, true
}

// IsTrusted reports whether deviceID is paired and not revoked.
func (s *DeviceStore) IsTrusted(deviceID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.reloadIfChangedLocked()
	rec, ok := s.data.Devices[deviceID]
	return ok && !rec.Revoked
}

// AdvanceSeq enforces strictly increasing per-device sequence numbers
// (replay protection) and persists the high-water mark.
func (s *DeviceStore) AdvanceSeq(deviceID string, seq int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.reloadIfChangedLocked()
	rec, ok := s.data.Devices[deviceID]
	if !ok || rec.Revoked {
		return fmt.Errorf("device %q is not trusted", deviceID)
	}
	if seq <= rec.LastSeq {
		return fmt.Errorf("sequence %d already seen (last %d); replay rejected", seq, rec.LastSeq)
	}
	rec.LastSeq = seq
	return s.saveLocked()
}

// Revoke untrusts a device immediately; its token stops working.
func (s *DeviceStore) Revoke(deviceID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.reloadIfChangedLocked()
	rec, ok := s.data.Devices[deviceID]
	if !ok {
		return fmt.Errorf("unknown device %q", deviceID)
	}
	rec.Revoked = true
	return s.saveLocked()
}
