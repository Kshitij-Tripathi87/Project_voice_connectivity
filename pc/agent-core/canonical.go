package pc

// Canonical transfer approval digest, shared verbatim with the phone's policy
// engine (Python/Kotlin). Field order and the \x1f separator are part of the
// wire contract; changing any field changes the digest and voids the approval.

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strconv"
)

const transferCanonicalVersion = "vanessa.transfer.v1"

// TransferDigest computes H over the exact transfer parameters.
func TransferDigest(toolID, toolVersion, source, destination string,
	size int64, sha256Hex, expiresAt string) string {
	parts := []string{
		transferCanonicalVersion,
		toolID,
		toolVersion,
		source,
		destination,
		strconv.FormatInt(size, 10),
		sha256Hex,
		expiresAt,
	}
	canonical := ""
	for i, p := range parts {
		if i > 0 {
			canonical += "\x1f"
		}
		canonical += p
	}
	sum := sha256.Sum256([]byte(canonical))
	return hex.EncodeToString(sum[:])
}

// TransferRequest is the phone's authorised transfer instruction.
type TransferRequest struct {
	TaskID         string `json:"task_id"`
	Source         string `json:"source"`
	Destination    string `json:"destination"`
	Size           int64  `json:"size"`
	SHA256         string `json:"sha256"`
	ApprovalDigest string `json:"approval_digest"`
	ExpiresAt      string `json:"expires_at"`
}

var _ = fmt.Sprintf
