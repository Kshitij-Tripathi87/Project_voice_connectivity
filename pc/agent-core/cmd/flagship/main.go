// flagship: a stdio JSON harness exposing the PC worker to the Python
// end-to-end driver. One JSON request per stdin line, one JSON response per
// stdout line. This is an integration harness, not the production transport.
package main

import (
	"bufio"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"time"

	pc "vanessa/pc"
)

type request struct {
	Op        string          `json:"op"`
	Self      string          `json:"self"`
	Envelope  json.RawMessage `json:"envelope"`
	TaskID    string          `json:"task_id"`
	Pattern   string          `json:"pattern"`
	Transfer  *pc.TransferRequest `json:"transfer"`
}

func main() {
	ledgerDir := flag.String("ledger", "", "durable ledger directory")
	self := flag.String("self", "pc-1", "this device id")
	grantsPath := flag.String("grants", "", "optional PC-owned grants config (production transport requires it)")
	flag.Parse()

	var worker *pc.Worker
	var err error
	if *grantsPath != "" {
		grants, gerr := pc.LoadGrants(*grantsPath)
		if gerr != nil {
			fatal(gerr)
		}
		worker, err = pc.NewWorkerWithGrants(*self, *ledgerDir, grants)
	} else {
		// Local stdio harness mode only; the network server never runs without grants.
		worker, err = pc.NewWorker(*self, *ledgerDir)
	}
	if err != nil {
		fatal(err)
	}
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 1<<20), 1<<20)
	out := bufio.NewWriter(os.Stdout)
	defer out.Flush()

	for scanner.Scan() {
		var req request
		if err := json.Unmarshal(scanner.Bytes(), &req); err != nil {
			respond(out, map[string]any{"error": "bad request: " + err.Error()})
			continue
		}
		respond(out, dispatch(worker, &req))
	}
}

func dispatch(w *pc.Worker, req *request) map[string]any {
	switch req.Op {
	case "accept":
		new, err := w.Accept(req.Envelope, time.Now())
		if err != nil {
			return map[string]any{"accepted": false, "error": err.Error()}
		}
		return map[string]any{"accepted": true, "new": new}
	case "search":
		cands, err := w.Search(req.TaskID, req.Pattern)
		if err != nil {
			return map[string]any{"error": err.Error()}
		}
		return map[string]any{"candidates": cands}
	case "transfer":
		res := w.Transfer(*req.Transfer)
		return map[string]any{"result": res}
	case "has":
		return map[string]any{"has": w.Has(req.TaskID)}
	default:
		return map[string]any{"error": "unknown op " + req.Op}
	}
}

func respond(w *bufio.Writer, v any) {
	b, err := json.Marshal(v)
	if err != nil {
		fmt.Fprintln(w, `{"error":"encode"}`)
		return
	}
	w.Write(b)
	w.WriteByte('\n')
	w.Flush()
}

func fatal(err error) {
	fmt.Fprintln(os.Stderr, "fatal:", err)
	os.Exit(1)
}
