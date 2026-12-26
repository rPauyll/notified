package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	pingEvery   = 45 * time.Second // under the 100 s after which common proxies drop a silent connection
	answerLimit = 30 * time.Second
	maxImage    = 5 << 20
	maxActions  = 3 // Android shows three buttons on a notification
)

//go:embed web/pair.html
var pairPage []byte

//go:embed web/pair.js
var pairScript []byte

type Manager struct {
	st   *Store
	ping time.Duration

	mu     sync.Mutex
	misses []time.Time // wrong pairing codes, to slow down guessing
}

func NewManager(st *Store) *Manager { return &Manager{st: st, ping: pingEvery} }

func (m *Manager) Run(ctx context.Context) {
	check, tidy := time.NewTicker(2*time.Second), time.NewTicker(time.Hour)
	version := m.st.version()
	defer check.Stop()
	defer tidy.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-check.C:
			if v := m.st.version(); v != version { // "notified remove-phone" is another program: make every stream look again
				version = v
				m.st.poke()
			}
			if err := m.st.GiveUp(answerLimit); err != nil {
				log.Printf("checking for unanswered taps: %v", err)
			}
		case <-tidy.C:
			if err := m.st.Tidy(); err != nil {
				log.Printf("tidying: %v", err)
			}
		}
	}
}

func (m *Manager) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { reply(w, 200, map[string]bool{"ok": true}) })
	mux.HandleFunc("GET /{$}", page(pairPage, "text/html; charset=utf-8"))
	mux.HandleFunc("GET /pair", page(pairPage, "text/html; charset=utf-8"))
	mux.HandleFunc("GET /pair.js", page(pairScript, "text/javascript; charset=utf-8"))

	mux.HandleFunc("POST /v1/pair", m.pair)
	mux.HandleFunc("GET /v1/stream", m.auth("devices", m.phoneStream))
	mux.HandleFunc("POST /v1/messages/{id}/act", m.auth("devices", m.act))
	mux.HandleFunc("GET /v1/images/{id}", m.auth("devices", m.image))
	mux.HandleFunc("GET /v1/workers", m.auth("devices", m.workers))
	mux.HandleFunc("POST /v1/test", m.auth("devices", m.test))
	mux.HandleFunc("DELETE /v1/me", m.auth("devices", func(w http.ResponseWriter, r *http.Request, id string) {
		if _, err := m.st.Remove("devices", id); err != nil {
			fail(w, 500, "couldn't remove this phone")
			return
		}
		reply(w, 200, map[string]bool{"ok": true})
	}))

	mux.HandleFunc("POST /v1/worker/messages", m.auth("workers", m.add))
	mux.HandleFunc("GET /v1/worker/stream", m.auth("workers", m.workerStream))
	mux.HandleFunc("POST /v1/worker/results", m.auth("workers", m.result))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Cache-Control", "no-store")
		mux.ServeHTTP(w, r)
	})
}

func page(b []byte, kind string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", kind)
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'")
		w.Write(b)
	}
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, why string) {
	reply(w, code, map[string]string{"error": why})
}

func bearer(r *http.Request) string {
	t, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok {
		return ""
	}
	return strings.TrimSpace(t)
}

func (m *Manager) auth(table string, h func(http.ResponseWriter, *http.Request, string)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := m.st.Who(table, bearer(r))
		if !ok {
			fail(w, 401, "not paired")
			return
		}
		h(w, r, id)
	}
}

func readJSON(w http.ResponseWriter, r *http.Request, limit int64, v any) bool {
	b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	if err != nil {
		fail(w, 413, "too big")
		return false
	}
	if err := json.Unmarshal(b, v); err != nil {
		fail(w, 400, "not valid JSON")
		return false
	}
	return true
}

func (m *Manager) tooManyMisses(add bool) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	cut := time.Now().Add(-time.Minute)
	keep := m.misses[:0]
	for _, t := range m.misses {
		if t.After(cut) {
			keep = append(keep, t)
		}
	}
	m.misses = keep
	if add {
		m.misses = append(m.misses, time.Now())
	}
	return len(m.misses) >= 20
}

func (m *Manager) pair(w http.ResponseWriter, r *http.Request) {
	var in struct{ Code, Name string }
	if !readJSON(w, r, 4096, &in) {
		return
	}
	if m.tooManyMisses(false) {
		fail(w, 429, "too many wrong codes, wait a minute")
		return
	}
	tok, err := m.st.Pair(in.Code, clip(in.Name, 60))
	if errors.Is(err, errGone) {
		m.tooManyMisses(true)
		fail(w, 403, "wrong or expired code")
		return
	}
	if err != nil {
		fail(w, 500, "couldn't pair")
		return
	}
	log.Printf("phone paired: %q", clip(in.Name, 60))
	reply(w, 200, map[string]any{"token": tok, "seq": m.st.Now()}) // a new phone starts from now, it doesn't ring for old news
}

// stream keeps a connection open and calls send whenever something may have changed.
func (m *Manager) stream(w http.ResponseWriter, r *http.Request, table string, send func(write func(any) error) error) {
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("X-Accel-Buffering", "no")
	rc := http.NewResponseController(w)
	write := func(v any) error {
		b, err := json.Marshal(v)
		if err != nil {
			return err
		}
		rc.SetWriteDeadline(time.Now().Add(15 * time.Second)) // a phone that vanished must not hold this forever
		if _, err := fmt.Fprintf(w, "data: %s\n\n", b); err != nil {
			return err
		}
		return rc.Flush()
	}
	hello := map[string]string{"t": "ping"}
	if write(hello) != nil {
		return
	}
	tick := time.NewTicker(m.ping)
	defer tick.Stop()
	token := bearer(r)
	for {
		wake := m.st.wait() // before reading, so nothing slips in between
		if _, ok := m.st.Who(table, token); !ok {
			return // removed while connected
		}
		if err := send(write); err != nil {
			return
		}
		select {
		case <-r.Context().Done():
			return
		case <-wake:
		case <-tick.C:
			if write(hello) != nil {
				return
			}
		}
	}
}

func (m *Manager) phoneStream(w http.ResponseWriter, r *http.Request, _ string) {
	since, _ := strconv.ParseInt(r.URL.Query().Get("since"), 10, 64)
	m.stream(w, r, "devices", func(write func(any) error) error {
		list, err := m.st.Since(since)
		if err != nil {
			return err
		}
		for _, msg := range list {
			if err := write(map[string]any{"t": "msg", "msg": msg}); err != nil {
				return err
			}
			since = msg.Seq
		}
		return nil
	})
}

func (m *Manager) workerStream(w http.ResponseWriter, r *http.Request, id string) {
	m.stream(w, r, "workers", func(write func(any) error) error {
		list, err := m.st.TakeCommands(id)
		if err != nil {
			return err
		}
		for _, c := range list {
			if err := write(map[string]any{"t": "run", "cmd": c}); err != nil {
				return err
			}
		}
		return nil
	})
}

func (m *Manager) act(w http.ResponseWriter, r *http.Request, _ string) {
	var in struct{ Action string }
	if !readJSON(w, r, 4096, &in) {
		return
	}
	switch err := m.st.Act(r.PathValue("id"), in.Action); {
	case err == nil:
		reply(w, 202, map[string]bool{"ok": true})
	case errors.Is(err, errBusy):
		fail(w, 409, "already answered")
	case errors.Is(err, errExpired):
		fail(w, 410, "too old")
	case errors.Is(err, errGone):
		fail(w, 404, "no such button")
	default:
		log.Printf("act: %v", err)
		fail(w, 500, "something went wrong")
	}
}

func (m *Manager) image(w http.ResponseWriter, r *http.Request, _ string) {
	b, err := m.st.Image(r.PathValue("id"))
	if err != nil {
		fail(w, 404, "no picture")
		return
	}
	w.Header().Set("Content-Type", http.DetectContentType(b))
	w.Write(b)
}

func (m *Manager) workers(w http.ResponseWriter, r *http.Request, _ string) {
	list, err := m.st.Workers()
	if err != nil {
		fail(w, 500, "couldn't list")
		return
	}
	type row struct {
		Name     string `json:"name"`
		Online   bool   `json:"online"`
		LastSeen int64  `json:"last_seen"`
	}
	out := []row{}
	for _, x := range list {
		out = append(out, row{x.Name, time.Now().Unix()-x.LastSeen < int64(2*m.ping/time.Second)+5, x.LastSeen})
	}
	reply(w, 200, map[string]any{"workers": out})
}

func (m *Manager) test(w http.ResponseWriter, r *http.Request, _ string) {
	now := time.Now()
	err := m.st.Add("", Incoming{ID: randomToken("")[:22], App: "notified", AppName: "Notified", Title: "This is a test", Body: "Tap the button to check that answers get back to your server.",
		Level: "normal", Actions: []Action{{ID: "ok", Label: "It works"}}, Created: now.Unix(), Expires: now.Add(time.Hour).Unix()})
	if err != nil {
		fail(w, 500, "couldn't send the test")
		return
	}
	reply(w, 202, map[string]bool{"ok": true})
}

var idShape = regexp.MustCompile(`^[A-Za-z0-9_-]{1,40}$`)

func (m *Manager) add(w http.ResponseWriter, r *http.Request, worker string) {
	var in Incoming
	if !readJSON(w, r, 8<<20, &in) {
		return
	}
	if why := checkIncoming(&in); why != "" {
		fail(w, 400, why)
		return
	}
	if err := m.st.Add(worker, in); err != nil {
		log.Printf("add: %v", err)
		fail(w, 500, "couldn't store the message")
		return
	}
	reply(w, 202, map[string]string{"id": in.ID})
}

// checkIncoming trims a message to sizes a phone can show, and says why when it can't be used.
func checkIncoming(in *Incoming) string {
	if !idShape.MatchString(in.ID) || !idShape.MatchString(in.App) {
		return "bad id"
	}
	in.Title, in.Body, in.AppName = clip(in.Title, 120), clip(in.Body, 2000), clip(in.AppName, 40)
	if in.Title == "" {
		return "title is missing"
	}
	if in.AppName == "" {
		in.AppName = in.App
	}
	switch in.Level {
	case "":
		in.Level = "normal"
	case "urgent", "normal", "quiet":
	default:
		return "level must be urgent, normal or quiet"
	}
	if in.URL != "" && (!(strings.HasPrefix(in.URL, "https://") || strings.HasPrefix(in.URL, "http://")) || len(in.URL) > 2000) {
		return "url must start with https:// or http://"
	}
	if len(in.Image) > maxImage {
		return "picture is over 5 MB"
	}
	if len(in.Image) > 0 {
		if k := http.DetectContentType(in.Image); k != "image/jpeg" && k != "image/png" && k != "image/webp" {
			return "picture must be JPEG, PNG or WebP"
		}
	}
	if len(in.Actions) > maxActions {
		return "at most 3 buttons"
	}
	return ""
}

func (m *Manager) result(w http.ResponseWriter, r *http.Request, worker string) {
	var in Result
	if !readJSON(w, r, 16384, &in) {
		return
	}
	in.Note = clip(in.Note, 200)
	if err := m.st.Finish(worker, in); err != nil {
		if errors.Is(err, errGone) {
			fail(w, 404, "no such command")
		} else {
			fail(w, 500, "couldn't store the result")
		}
		return
	}
	reply(w, 200, map[string]bool{"ok": true})
}

// clip cuts text to n letters and drops control characters.
func clip(s string, n int) string {
	s = strings.TrimSpace(strings.Map(func(r rune) rune {
		if (r < 32 && r != '\n') || r == 127 || r == utf8.RuneError {
			return -1
		}
		return r
	}, s))
	if utf8.RuneCountInString(s) <= n {
		return s
	}
	return strings.TrimSpace(string([]rune(s)[:n-1])) + "…"
}
