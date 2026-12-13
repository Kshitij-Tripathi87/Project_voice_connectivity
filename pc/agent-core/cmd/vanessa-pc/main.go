// vanessa-pc: the production Windows companion server (Day 2).
//
// It refuses to serve without a PC-owned grants config file: authentication
// alone must never make an over-permissive worker reachable. Pairing codes
// are minted on the PC operator's console (-paircode) and entered on the
// phone; devices can be revoked the same way (-revoke).
package main

import (
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"time"

	pc "vanessa/pc"
)

func fatal(err error) {
	fmt.Fprintln(os.Stderr, "vanessa-pc:", err)
	os.Exit(1)
}

func main() {
	configPath := flag.String("config", "", "PC grants config JSON (required to serve)")
	stateDir := flag.String("state", "vanessa-state", "state directory (devices, TLS cert, ledger)")
	addr := flag.String("addr", "0.0.0.0:9847", "listen address")
	pairCode := flag.Bool("paircode", false, "mint a one-time pairing code and exit")
	revoke := flag.String("revoke", "", "revoke a paired device id and exit")
	fingerprintOnly := flag.Bool("fingerprint", false, "print the TLS certificate fingerprint and exit")
	flag.Parse()

	store, err := pc.OpenDeviceStore(*stateDir)
	if err != nil {
		fatal(err)
	}
	if *pairCode {
		code, err := store.StartPairing(time.Now())
		if err != nil {
			fatal(err)
		}
		fmt.Printf("Pairing code: %s (valid 5 minutes, one use)\n", code)
		fmt.Println("Enter it on the phone within 5 minutes.")
		return
	}
	if *revoke != "" {
		if err := store.Revoke(*revoke); err != nil {
			fatal(err)
		}
		fmt.Printf("Revoked device %s\n", *revoke)
		return
	}
	_, fingerprint, err := pc.LoadOrCreateTLSConfig(*stateDir)
	if err != nil {
		fatal(err)
	}
	if *fingerprintOnly {
		fmt.Println(fingerprint)
		return
	}
	if *configPath == "" {
		fatal(fmt.Errorf("refusing to serve without -config: PC-owned grants are required before any transport is exposed"))
	}
	grants, err := pc.LoadGrants(*configPath)
	if err != nil {
		fatal(err)
	}
	worker, err := pc.NewWorkerWithGrants(grants.DeviceID, filepath.Join(*stateDir, "ledger"), grants)
	if err != nil {
		fatal(err)
	}
	tlsConfig, _, err := pc.LoadOrCreateTLSConfig(*stateDir)
	if err != nil {
		fatal(err)
	}
	server := pc.NewServer(worker, store, fingerprint)
	fmt.Printf("Vanessa PC %s listening on %s\n", grants.DeviceID, *addr)
	fmt.Printf("Certificate fingerprint (confirm on the phone at pairing): %s\n", fingerprint)
	fmt.Printf("Granted tools: %v\n", grants.Tools)
	if err := server.ServeTLS(*addr, tlsConfig); err != nil {
		fatal(err)
	}
}
