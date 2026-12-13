package pc

import (
	"path/filepath"
	"testing"
	"time"
)

func openTestStore(t *testing.T) *DeviceStore {
	t.Helper()
	s, err := OpenDeviceStore(filepath.Join(t.TempDir(), "state"))
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func pairDevice(t *testing.T, s *DeviceStore, now time.Time) (deviceID, token string) {
	t.Helper()
	code, err := s.StartPairing(now)
	if err != nil {
		t.Fatal(err)
	}
	token, err = s.CompletePairing("phone-1", "Pixel", code, now)
	if err != nil {
		t.Fatal(err)
	}
	return "phone-1", token
}

func TestPairingHappyPath(t *testing.T) {
	now := time.Now()
	s := openTestStore(t)
	deviceID, token := pairDevice(t, s, now)
	if !s.IsTrusted(deviceID) {
		t.Fatal("paired device must be trusted")
	}
	if !s.VerifyToken(deviceID, token) {
		t.Fatal("issued token must verify")
	}
	if s.VerifyToken(deviceID, "wrong-token") {
		t.Fatal("wrong token must not verify")
	}
}

func TestPairingCodeIsOneTime(t *testing.T) {
	now := time.Now()
	s := openTestStore(t)
	code, _ := s.StartPairing(now)
	if _, err := s.CompletePairing("phone-1", "", code, now); err != nil {
		t.Fatal(err)
	}
	if _, err := s.CompletePairing("phone-2", "", code, now); err == nil {
		t.Fatal("consumed pairing code must not pair a second device")
	}
}

func TestPairingWrongAndExpiredCodesRejected(t *testing.T) {
	now := time.Now()
	s := openTestStore(t)
	code, _ := s.StartPairing(now)
	wrong := "000000"
	if code == wrong {
		wrong = "999999"
	}
	if _, err := s.CompletePairing("phone-1", "", wrong, now); err == nil {
		t.Fatal("wrong code must be rejected")
	}
	if _, err := s.CompletePairing("phone-1", "", code, now.Add(10*time.Minute)); err == nil {
		t.Fatal("expired code must be rejected")
	}
}

func TestRevocationBlocksTokenAndSequence(t *testing.T) {
	now := time.Now()
	s := openTestStore(t)
	deviceID, token := pairDevice(t, s, now)
	if err := s.AdvanceSeq(deviceID, 1); err != nil {
		t.Fatal(err)
	}
	if err := s.Revoke(deviceID); err != nil {
		t.Fatal(err)
	}
	if s.IsTrusted(deviceID) || s.VerifyToken(deviceID, token) {
		t.Fatal("revoked device must not be trusted or verify")
	}
	if err := s.AdvanceSeq(deviceID, 2); err == nil {
		t.Fatal("revoked device must not advance sequence")
	}
}

func TestSequenceReplayRejectedAndPersisted(t *testing.T) {
	now := time.Now()
	dir := filepath.Join(t.TempDir(), "state")
	s, err := OpenDeviceStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	deviceID, _ := pairDevice(t, s, now)
	if err := s.AdvanceSeq(deviceID, 41); err != nil {
		t.Fatal(err)
	}
	if err := s.AdvanceSeq(deviceID, 41); err == nil {
		t.Fatal("replayed sequence must be rejected")
	}
	if err := s.AdvanceSeq(deviceID, 7); err == nil {
		t.Fatal("out-of-order sequence must be rejected")
	}
	reopened, err := OpenDeviceStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	if err := reopened.AdvanceSeq(deviceID, 41); err == nil {
		t.Fatal("sequence high-water mark must survive reopen (restart replay)")
	}
	if err := reopened.AdvanceSeq(deviceID, 42); err != nil {
		t.Fatalf("next sequence after reopen must pass: %v", err)
	}
}
