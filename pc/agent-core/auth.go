// Authenticated frame MAC (Day 2, step 3). Shared byte-for-byte with the
// Android client and the Python integration tests:
//
//	MAC = HMAC-SHA256(deviceToken,
//	      "vanessa.auth.v1\n" + device_id + "\n" + seq + "\n" + nonce +
//	      "\n" + ts + "\n" + op + "\n" + hex(sha256(bodyRaw)))
//
// bodyRaw is the exact JSON bytes of the frame's `body` member as sent.
// Golden vector (device token hex
// 00112233...eeff, device phone-1, seq 7, nonce nonce-abc, ts 1767225600,
// op search, body {"task_id":"task-1","pattern":"report.pdf"}):
// mac = 43f581404429bc7b6a73d653783070b265d94cef8fad51c86411a294db45effd
package pc

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strconv"
	"strings"
)

// AuthCanonicalVersion prefixes every frame MAC computation.
const AuthCanonicalVersion = "vanessa.auth.v1"

// FrameMAC computes the transport authentication tag for one frame.
func FrameMAC(key []byte, deviceID string, seq int64, nonce string, ts int64, op string, bodyRaw []byte) string {
	bodyHash := sha256.Sum256(bodyRaw)
	canonical := strings.Join([]string{
		AuthCanonicalVersion,
		deviceID,
		strconv.FormatInt(seq, 10),
		nonce,
		strconv.FormatInt(ts, 10),
		op,
		hex.EncodeToString(bodyHash[:]),
	}, "\n")
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte(canonical))
	return hex.EncodeToString(mac.Sum(nil))
}

// CertFingerprint renders a DER certificate SHA-256 fingerprint in the
// colon-separated form shown to the user at pairing time.
func CertFingerprint(der []byte) string {
	sum := sha256.Sum256(der)
	hexStr := hex.EncodeToString(sum[:])
	parts := make([]string, 0, len(hexStr)/2)
	for i := 0; i < len(hexStr); i += 2 {
		parts = append(parts, hexStr[i:i+2])
	}
	return strings.Join(parts, ":")
}

// SHA256Hex is a small helper shared with tests/e2e drivers.
func SHA256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

var _ = fmt.Sprintf
