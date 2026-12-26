package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/subtle"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os/exec"
	"strings"
	"time"
)

const workerSchema = `
CREATE TABLE IF NOT EXISTS tickets(ticket TEXT PRIMARY KEY, app TEXT NOT NULL, action TEXT NOT NULL, params TEXT NOT NULL, expires INT NOT NULL, used INT NOT NULL);
CREATE TABLE IF NOT EXISTS outbox(id TEXT PRIMARY KEY, body BLOB NOT NULL, created INT NOT NULL);
CREATE TABLE IF NOT EXISTS results(id TEXT PRIMARY KEY, body BLOB NOT NULL, created INT NOT NULL);
`

// Worker sits next to your apps. It takes their messages, and runs the commands from its own config
// when a button is tapped. The manager can only hand back tickets this worker made itself.
type WorkerProc struct {
	cfg     *Config
	db      *sql.DB
	manager string
	token   string
	api     *http.Client // short calls to the manager
	long    *http.Client // the stream
	apps    *http.Client // calls to your apps
	kick    chan struct{}
	idle    time.Duration
}

func NewWorker(cfg *Config, dbPath, manager, token string) (*WorkerProc, error) {
	db, err := openDB(dbPath, workerSchema)
	if err != nil {
		return nil, err
	}
	noFollow := func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	return &WorkerProc{cfg: cfg, db: db, manager: strings.TrimRight(manager, "/"), token: token,
		api: &http.Client{Timeout: 20 * time.Second, CheckRedirect: noFollow},
		long: &http.Client{CheckRedirect: noFollow, Transport: &http.Transport{DialContext: (&net.Dialer{Timeout: 10 * time.Second}).DialContext,
			ResponseHeaderTimeout: 20 * time.Second, Proxy: http.ProxyFromEnvironment}},
		apps: &http.Client{CheckRedirect: noFollow}, // a redirect (say, to a login page) means it did not work
		kick: make(chan struct{}, 1), idle: 2*pingEvery + 10*time.Second}, nil
}

// SendRequest is what an app posts to /send.
type SendRequest struct {
	Title   string            `json:"title"`
	Body    string            `json:"body"`
	Level   string            `json:"level"`
	URL     string            `json:"url"`
	Image   []byte            `json:"image"` // base64 in the JSON
	Actions []string          `json:"actions"`
	Params  map[string]string `json:"params"`
}

func (w *WorkerProc) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(rw http.ResponseWriter, r *http.Request) { reply(rw, 200, map[string]bool{"ok": true}) })
	mux.HandleFunc("POST /send", func(rw http.ResponseWriter, r *http.Request) {
		id, app := w.appFor(bearer(r))
		if app == nil {
			fail(rw, 401, "unknown key")
			return
		}
		var in SendRequest
		if !readJSON(rw, r, 8<<20, &in) {
			return
		}
		mid, why, err := w.accept(id, app, in)
		switch {
		case err != nil:
			log.Printf("send: %v", err)
			fail(rw, 500, "couldn't store the message")
		case why != "":
			fail(rw, 400, why)
		default:
			reply(rw, 202, map[string]string{"id": mid})
		}
	})
	return mux
}

func (w *WorkerProc) appFor(key string) (string, *App) {
	var id string
	var app *App
	for i, a := range w.cfg.Apps {
		if subtle.ConstantTimeCompare([]byte(a.Key), []byte(key)) == 1 {
			id, app = i, a
		}
	}
	return id, app
}

// accept checks a message, makes a ticket for each button, and puts it in the outbox.
func (w *WorkerProc) accept(appID string, app *App, in SendRequest) (id, why string, err error) {
	now := time.Now()
	m := Incoming{ID: randomToken("")[:22], App: appID, AppName: app.Name, Title: in.Title, Body: in.Body, Level: in.Level, URL: in.URL,
		Image: in.Image, Actions: []Action{}, Created: now.Unix()}
	params, _ := json.Marshal(in.Params)
	type row struct {
		ticket, action string
		expires        int64
	}
	var rows []row
	seen := map[string]bool{}
	for _, name := range in.Actions {
		def := app.Actions[name]
		if def == nil {
			return "", fmt.Sprintf("%s has no button called %q in the worker's config", appID, name), nil
		}
		if seen[name] {
			return "", "the same button twice", nil
		}
		seen[name] = true
		if _, err := def.prepare(in.Params); err != nil {
			return "", fmt.Sprintf("button %q: %v", name, err), nil
		}
		t := row{randomToken(""), name, now.Add(def.Expires).Unix()}
		rows = append(rows, t)
		m.Expires = max(m.Expires, t.expires)
		m.Actions = append(m.Actions, Action{ID: name, Label: def.Label, Style: def.Style, Confirm: def.Confirm, Working: def.Working, KeepOpen: def.KeepOpen, Ticket: t.ticket})
	}
	if why := checkIncoming(&m); why != "" {
		return "", why, nil
	}
	body, err := json.Marshal(m)
	if err != nil {
		return "", "", err
	}
	tx, err := w.db.Begin()
	if err != nil {
		return "", "", err
	}
	defer tx.Rollback()
	for _, r := range rows {
		if _, err := tx.Exec("INSERT INTO tickets VALUES(?,?,?,?,?,0)", r.ticket, appID, r.action, string(params), r.expires); err != nil {
			return "", "", err
		}
	}
	if _, err := tx.Exec("INSERT INTO outbox VALUES(?,?,?)", m.ID, body, now.Unix()); err != nil {
		return "", "", err
	}
	if err := tx.Commit(); err != nil {
		return "", "", err
	}
	w.nudge()
	return m.ID, "", nil
}

func (w *WorkerProc) nudge() {
	select {
	case w.kick <- struct{}{}:
	default:
	}
}

func (w *WorkerProc) Run(ctx context.Context) {
	go w.deliver(ctx)
	wait := time.Second
	for ctx.Err() == nil {
		start := time.Now()
		err := w.listen(ctx)
		if ctx.Err() != nil {
			return
		}
		if time.Since(start) > time.Minute {
			wait = time.Second
		}
		log.Printf("connection to the manager ended (%v), trying again in %s", err, wait)
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait):
		}
		wait = min(wait*2, 30*time.Second)
	}
}

func (w *WorkerProc) request(ctx context.Context, method, path string, body []byte) (*http.Request, error) {
	r, err := http.NewRequestWithContext(ctx, method, w.manager+path, bytes.NewReader(body))
	if err == nil {
		r.Header.Set("Authorization", "Bearer "+w.token)
		r.Header.Set("Content-Type", "application/json")
	}
	return r, err
}

// listen reads commands until the connection drops or goes silent.
func (w *WorkerProc) listen(ctx context.Context) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	r, err := w.request(ctx, "GET", "/v1/worker/stream", nil)
	if err != nil {
		return err
	}
	resp, err := w.long.Do(r)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return fmt.Errorf("the manager answered %d", resp.StatusCode)
	}
	log.Printf("connected to the manager")
	w.nudge()
	quiet := time.AfterFunc(w.idle, cancel)
	defer quiet.Stop()
	sc := bufio.NewScanner(resp.Body)
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		quiet.Reset(w.idle)
		line, ok := strings.CutPrefix(sc.Text(), "data: ")
		if !ok {
			continue
		}
		var ev struct {
			T   string  `json:"t"`
			Cmd Command `json:"cmd"`
		}
		if json.Unmarshal([]byte(line), &ev) == nil && ev.T == "run" {
			go w.handle(ev.Cmd)
		}
	}
	if err := sc.Err(); err != nil {
		return err
	}
	return io.EOF
}

func (w *WorkerProc) handle(c Command) {
	res := w.runTicket(c)
	res.ID = c.ID
	log.Printf("button %q: ok=%v, %s", c.Action, res.OK, res.Note)
	b, _ := json.Marshal(res)
	if _, err := w.db.Exec("INSERT OR REPLACE INTO results VALUES(?,?,?)", c.ID, b, time.Now().Unix()); err != nil {
		log.Printf("storing a result: %v", err)
	}
	w.nudge()
}

// runTicket is the safety gate: the ticket must be ours, fresh, unused, and for this button.
func (w *WorkerProc) runTicket(c Command) Result {
	var appID, action, raw string
	now := time.Now().Unix()
	err := w.db.QueryRow("UPDATE tickets SET used=1 WHERE ticket=? AND action=? AND used=0 AND expires>? RETURNING app,action,params", c.Ticket, c.Action, now).
		Scan(&appID, &action, &raw)
	if err != nil {
		return Result{Note: "This button was already used or is too old."}
	}
	app := w.cfg.Apps[appID]
	if app == nil || app.Actions[action] == nil {
		return Result{Note: "This button isn't set up any more."}
	}
	var params map[string]string
	json.Unmarshal([]byte(raw), &params)
	res := app.Actions[action].run(w.apps, app.Name, params)
	if res.Retry {
		w.db.Exec("UPDATE tickets SET used=0 WHERE ticket=?", c.Ticket)
	}
	return res
}

type prepared struct {
	url, body string
	argv      []string
}

func (d *ActionDef) prepare(params map[string]string) (p prepared, err error) {
	if d.HTTP != nil {
		if p.url, err = fill(d.HTTP.URL, params, escapePart); err != nil {
			return
		}
		p.body, err = fill(d.HTTP.Body, params, func(s string) string {
			b, _ := json.Marshal(s)
			return string(b[1 : len(b)-1])
		})
		return
	}
	for _, a := range d.Command {
		s, err := fill(a, params, func(s string) string { return strings.ReplaceAll(s, "\x00", "") })
		if err != nil {
			return p, err
		}
		if paramRef.MatchString(a) && strings.HasPrefix(s, "-") {
			return p, errors.New("a value can't start with -") // it would turn into an option of the program
		}
		p.argv = append(p.argv, s)
	}
	return
}

// escapePart keeps a value inside its spot in the address, dots included ("..").
func escapePart(s string) string {
	s = strings.ReplaceAll(url.QueryEscape(s), "+", "%20")
	if strings.Trim(s, ".") == "" {
		s = strings.ReplaceAll(s, ".", "%2E")
	}
	return s
}

func (d *ActionDef) run(client *http.Client, app string, params map[string]string) Result {
	p, err := d.prepare(params)
	if err != nil {
		return Result{Note: "This button isn't set up right."}
	}
	ctx, cancel := context.WithTimeout(context.Background(), d.Timeout)
	defer cancel()
	if d.HTTP == nil {
		cmd := exec.CommandContext(ctx, p.argv[0], p.argv[1:]...) // no shell: values stay values
		cmd.WaitDelay = time.Second
		out, err := cmd.CombinedOutput()
		if err == nil {
			return Result{OK: true, Note: d.Done}
		}
		log.Printf("command %q failed: %v: %s", p.argv[0], err, clip(string(out), 300))
		if errors.Is(err, exec.ErrNotFound) {
			return Result{Retry: true, Note: "The program for this button wasn't found."}
		}
		if ctx.Err() != nil {
			return Result{Note: app + " took too long. Check it yourself."}
		}
		return Result{Retry: true, Note: "That didn't work."}
	}
	r, err := http.NewRequestWithContext(ctx, d.HTTP.Method, p.url, strings.NewReader(p.body))
	if err != nil {
		return Result{Note: "This button isn't set up right."}
	}
	r.Header.Set("Accept", "application/json")
	if p.body != "" {
		r.Header.Set("Content-Type", "application/json")
	}
	for k, v := range d.HTTP.Headers {
		r.Header.Set(k, v)
	}
	resp, err := client.Do(r)
	if err != nil {
		var op *net.OpError
		if errors.As(err, &op) && op.Op == "dial" { // never got there, so nothing happened
			return Result{Retry: true, Note: "Couldn't reach " + app + ". Nothing was done."}
		}
		return Result{Note: "No clear answer from " + app + ". Check it yourself."}
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	var said struct {
		Message string `json:"message"`
	}
	json.Unmarshal(b, &said)
	said.Message = clip(said.Message, 200)
	if resp.StatusCode >= 200 && resp.StatusCode < 300 {
		if said.Message == "" {
			said.Message = d.Done
		}
		return Result{OK: true, Note: said.Message}
	}
	log.Printf("%s answered %d", app, resp.StatusCode)
	if said.Message == "" {
		said.Message = app + " refused."
	}
	return Result{Retry: resp.StatusCode != http.StatusGone, Note: said.Message}
}

// deliver empties the outbox, and keeps trying while the manager is away.
func (w *WorkerProc) deliver(ctx context.Context) {
	t := time.NewTicker(10 * time.Second)
	defer t.Stop()
	for {
		w.flush(ctx, "results", "/v1/worker/results")
		w.flush(ctx, "outbox", "/v1/worker/messages")
		cut := time.Now().Add(-24 * time.Hour).Unix()
		for _, q := range []string{"DELETE FROM outbox WHERE created<?", "DELETE FROM results WHERE created<?", "DELETE FROM tickets WHERE expires<?"} {
			w.db.Exec(q, cut)
		}
		select {
		case <-ctx.Done():
			return
		case <-w.kick:
		case <-t.C:
		}
	}
}

func (w *WorkerProc) flush(ctx context.Context, table, path string) {
	for ctx.Err() == nil {
		var id string
		var body []byte
		if w.db.QueryRow("SELECT id,body FROM "+table+" ORDER BY created,rowid LIMIT 1").Scan(&id, &body) != nil {
			return
		}
		r, err := w.request(ctx, "POST", path, body)
		if err != nil {
			return
		}
		resp, err := w.api.Do(r)
		if err != nil {
			log.Printf("can't reach the manager: %v", err)
			return
		}
		io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		resp.Body.Close()
		switch {
		case resp.StatusCode < 300:
		case resp.StatusCode == 400 || resp.StatusCode == 404 || resp.StatusCode == 413:
			log.Printf("the manager refused %s %s (%d), dropping it", table, id, resp.StatusCode)
		default:
			log.Printf("the manager answered %d, will try again", resp.StatusCode)
			return
		}
		if _, err := w.db.Exec("DELETE FROM "+table+" WHERE id=?", id); err != nil {
			log.Printf("outbox: %v", err)
			return
		}
	}
}
