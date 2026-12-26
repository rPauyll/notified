package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

const key = "test-key-0123456789abcdef"

type rig struct {
	t      *testing.T
	st     *Store
	mgr    *httptest.Server
	wrk    *WorkerProc
	apps   *httptest.Server
	phone  string
	stopWk context.CancelFunc
}

func newRig(t *testing.T, yaml string) *rig {
	t.Helper()
	st, err := OpenStore(filepath.Join(t.TempDir(), "m.db"))
	if err != nil {
		t.Fatal(err)
	}
	m := NewManager(st)
	mgr := httptest.NewServer(m.Handler())
	tok, _ := st.PutWorker("w")
	cfg, err := ParseConfig([]byte(yaml))
	if err != nil {
		t.Fatal(err)
	}
	w, err := NewWorker(cfg, filepath.Join(t.TempDir(), "w.db"), mgr.URL, tok)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { w.Run(ctx); close(done) }()
	r := &rig{t: t, st: st, mgr: mgr, wrk: w, apps: httptest.NewServer(w.Handler()), stopWk: func() { cancel(); <-done }}
	code, _ := st.NewCode(time.Minute)
	resp := r.call("POST", mgr.URL+"/v1/pair", "", `{"code":"`+strings.ToLower(code[:4])+"-"+code[4:]+`","name":"phone"}`)
	var out struct{ Token string }
	json.Unmarshal(resp.body, &out)
	if r.phone = out.Token; r.phone == "" {
		t.Fatalf("pairing failed: %d %s", resp.code, resp.body)
	}
	t.Cleanup(func() { cancel(); mgr.CloseClientConnections(); mgr.Close(); r.apps.Close() })
	return r
}

type answer struct {
	code int
	body []byte
}

func (r *rig) call(method, url, tok, body string) answer {
	r.t.Helper()
	q, _ := http.NewRequest(method, url, strings.NewReader(body))
	q.Header.Set("Authorization", "Bearer "+tok)
	resp, err := http.DefaultClient.Do(q)
	if err != nil {
		r.t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return answer{resp.StatusCode, b}
}

func (r *rig) send(body string) string {
	r.t.Helper()
	a := r.call("POST", r.apps.URL+"/send", key, body)
	var out struct{ ID string }
	json.Unmarshal(a.body, &out)
	if a.code != 202 || out.ID == "" {
		r.t.Fatalf("send: %d %s", a.code, a.body)
	}
	return out.ID
}

func (r *rig) until(id string, ok func(Message) bool) Message {
	r.t.Helper()
	var last Message
	for end := time.Now().Add(5 * time.Second); time.Now().Before(end); time.Sleep(10 * time.Millisecond) {
		list, err := r.st.Since(0)
		if err != nil {
			r.t.Fatal(err)
		}
		for _, m := range list {
			if m.ID == id {
				if last = m; ok(m) {
					return m
				}
			}
		}
	}
	r.t.Fatalf("message never got there, last: %+v", last)
	return last
}

func (r *rig) act(id, action string) int {
	return r.call("POST", r.mgr.URL+"/v1/messages/"+id+"/act", r.phone, `{"action":"`+action+`"}`).code
}

func state(s string) func(Message) bool { return func(m Message) bool { return m.State == s } }

func conf(url string) string {
	return `
apps:
  backup:
    name: Backup
    key: ` + key + `
    actions:
      pause: {label: Pause, done: Paused, keep_open: true, http: {url: "` + url + `/p/{{id}}"}}
      stop: {label: Stop, style: danger, confirm: "Sure?", http: {url: "` + url + `/stop"}}
`
}

func TestTapRunsTheCommandAndTheOtherButtonStays(t *testing.T) {
	var hits []string
	var mu sync.Mutex
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		hits = append(hits, r.Method+" "+r.URL.EscapedPath())
		mu.Unlock()
	}))
	defer app.Close()
	r := newRig(t, conf(app.URL))
	id := r.send(`{"title":"Print failed","actions":["pause","stop"],"params":{"id":"../x y"}}`)
	m := r.until(id, state("open"))
	if len(m.Actions) != 2 || m.Actions[0].Ticket != "" || m.Actions[1].Confirm != "Sure?" || m.AppName != "Backup" {
		t.Fatalf("%+v", m)
	}
	if c := r.act(id, "pause"); c != 202 {
		t.Fatal(c)
	}
	m = r.until(id, func(m Message) bool { return m.Note == "Paused" })
	if m.State != "open" || len(m.Actions) != 1 || m.Actions[0].ID != "stop" {
		t.Fatalf("%+v", m)
	}
	if c := r.act(id, "pause"); c != 404 {
		t.Fatalf("a used button must be gone, got %d", c)
	}
	r.act(id, "stop")
	if m = r.until(id, state("done")); len(m.Actions) != 0 {
		t.Fatalf("%+v", m)
	}
	mu.Lock()
	defer mu.Unlock()
	if strings.Join(hits, ",") != "POST /p/..%2Fx%20y,POST /stop" {
		t.Fatal(hits)
	}
}

func TestTwoTapsAtOnceRunOnce(t *testing.T) {
	var n atomic.Int32
	app := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { n.Add(1); time.Sleep(50 * time.Millisecond) }))
	defer app.Close()
	r := newRig(t, conf(app.URL))
	id := r.send(`{"title":"x","actions":["stop"]}`)
	r.until(id, state("open"))
	var won atomic.Int32
	var wg sync.WaitGroup
	for range 10 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if r.act(id, "stop") == 202 {
				won.Add(1)
			}
		}()
	}
	wg.Wait()
	r.until(id, state("done"))
	if won.Load() != 1 || n.Load() != 1 {
		t.Fatalf("won %d, ran %d", won.Load(), n.Load())
	}
}

func TestAManagerCannotRunWhatWasNotOffered(t *testing.T) {
	r := newRig(t, conf("http://127.0.0.1:1"))
	id := r.send(`{"title":"x","actions":["pause"],"params":{"id":"1"}}`)
	r.until(id, state("open"))
	var ticket string
	if err := r.wrk.db.QueryRow("SELECT ticket FROM tickets").Scan(&ticket); err != nil {
		t.Fatal(err)
	}
	for _, c := range []Command{{Action: "stop", Ticket: ticket}, {Action: "pause", Ticket: "made-up"}, {Action: "pause"}} {
		if res := r.wrk.runTicket(c); res.OK || !strings.Contains(res.Note, "already used") {
			t.Fatalf("%+v ran: %+v", c, res)
		}
	}
	r.wrk.db.Exec("UPDATE tickets SET expires=1")
	if res := r.wrk.runTicket(Command{Action: "pause", Ticket: ticket}); !strings.Contains(res.Note, "too old") {
		t.Fatalf("%+v", res)
	}
}

func TestTicketWorksOnce(t *testing.T) {
	var n atomic.Int32
	app := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { n.Add(1) }))
	defer app.Close()
	r := newRig(t, conf(app.URL))
	r.send(`{"title":"x","actions":["stop"]}`)
	var ticket string
	r.wrk.db.QueryRow("SELECT ticket FROM tickets").Scan(&ticket)
	a, b := r.wrk.runTicket(Command{Action: "stop", Ticket: ticket}), r.wrk.runTicket(Command{Action: "stop", Ticket: ticket})
	if !a.OK || b.OK || n.Load() != 1 {
		t.Fatal(a, b, n.Load())
	}
}

func TestAppDownLetsYouTryAgain(t *testing.T) {
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, `{"message":"Stopped at 43%"}`) }))
	addr := app.Listener.Addr().String()
	app.Close()
	r := newRig(t, conf("http://"+addr))
	id := r.send(`{"title":"x","actions":["stop"]}`)
	r.until(id, state("open"))
	r.act(id, "stop")
	m := r.until(id, state("failed"))
	if m.Note != "Couldn't reach Backup. Nothing was done." || len(m.Actions) != 1 {
		t.Fatalf("%+v", m)
	}
	if c := r.act(id, "stop"); c != 202 {
		t.Fatalf("retry refused: %d", c)
	}
}

func TestRedirectToLoginIsNotSuccess(t *testing.T) {
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { http.Redirect(w, r, "/login", 303) }))
	defer app.Close()
	r := newRig(t, conf(app.URL))
	id := r.send(`{"title":"x","actions":["stop"]}`)
	r.until(id, state("open"))
	r.act(id, "stop")
	if m := r.until(id, state("failed")); m.Note != "Backup refused." {
		t.Fatalf("%+v", m)
	}
}

func TestOfflineWorkerCancelsTheTapForGood(t *testing.T) {
	var n atomic.Int32
	app := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { n.Add(1) }))
	defer app.Close()
	r := newRig(t, conf(app.URL))
	id := r.send(`{"title":"x","actions":["stop"]}`)
	r.until(id, state("open"))
	r.stopWk()
	time.Sleep(50 * time.Millisecond)
	r.mgr.CloseClientConnections()
	time.Sleep(50 * time.Millisecond)
	if c := r.act(id, "stop"); c != 202 {
		t.Fatal(c)
	}
	if err := r.st.GiveUp(-time.Second); err != nil {
		t.Fatal(err)
	}
	m := r.until(id, state("failed"))
	if m.Note != "Couldn't reach Backup. Nothing was done." || len(m.Actions) != 1 {
		t.Fatalf("%+v", m)
	}
	ctx, cancel := context.WithCancel(context.Background()) // the worker comes back: the old tap must not run
	defer cancel()
	go r.wrk.Run(ctx)
	time.Sleep(300 * time.Millisecond)
	if n.Load() != 0 {
		t.Fatal("a cancelled tap ran later")
	}
}

func TestLateAnswerCorrectsTheMessage(t *testing.T) {
	r := newRig(t, conf("http://127.0.0.1:1"))
	r.stopWk()
	wid := ""
	r.st.db.QueryRow("SELECT id FROM workers").Scan(&wid)
	now := time.Now().Unix()
	r.st.Add(wid, Incoming{ID: "m1", App: "p", AppName: "Backup", Title: "t", Level: "normal", Actions: []Action{{ID: "a", Label: "A", Ticket: "x"}}, Created: now, Expires: now + 60})
	r.act("m1", "a")
	cmds, _ := r.st.TakeCommands(wid)
	if len(cmds) != 1 || cmds[0].Ticket != "x" {
		t.Fatalf("%+v", cmds)
	}
	r.st.GiveUp(-time.Second)
	if m := r.until("m1", state("failed")); !strings.HasPrefix(m.Note, "No answer from Backup") || len(m.Actions) != 0 {
		t.Fatalf("%+v", m)
	}
	if err := r.st.Finish("someone-else", Result{ID: cmds[0].ID, OK: true}); !errors.Is(err, errGone) {
		t.Fatal("another worker could answer")
	}
	if err := r.st.Finish(wid, Result{ID: cmds[0].ID, OK: true, Note: "Paused"}); err != nil {
		t.Fatal(err)
	}
	r.until("m1", func(m Message) bool { return m.State == "done" && m.Note == "Paused" })
}

func TestMessagesWaitWhileTheManagerIsAway(t *testing.T) {
	st, _ := OpenStore(filepath.Join(t.TempDir(), "m.db"))
	tok, _ := st.PutWorker("w")
	var up atomic.Bool
	h := NewManager(st).Handler()
	mgr := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !up.Load() {
			w.WriteHeader(502)
			return
		}
		h.ServeHTTP(w, r)
	}))
	defer func() { mgr.CloseClientConnections(); mgr.Close() }()
	cfg, _ := ParseConfig([]byte(conf("http://127.0.0.1:1")))
	w, _ := NewWorker(cfg, filepath.Join(t.TempDir(), "w.db"), mgr.URL, tok)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if _, why, err := w.accept("backup", cfg.Apps["backup"], SendRequest{Title: "hello"}); why != "" || err != nil {
		t.Fatal(why, err)
	}
	w.flush(ctx, "outbox", "/v1/worker/messages")
	up.Store(true)
	w.flush(ctx, "outbox", "/v1/worker/messages")
	if l, _ := st.Since(0); len(l) != 1 || l[0].Title != "hello" {
		t.Fatalf("%+v", l)
	}
}

func TestStreamCatchesUpAndStaysLive(t *testing.T) {
	r := newRig(t, conf("http://127.0.0.1:1"))
	first := r.send(`{"title":"one"}`)
	one := r.until(first, state("open"))
	q, _ := http.NewRequest("GET", r.mgr.URL+"/v1/stream?since=0", nil)
	q.Header.Set("Authorization", "Bearer "+r.phone)
	resp, err := http.DefaultClient.Do(q)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	got := make(chan Message, 10)
	go func() {
		defer close(got)
		sc := bufio.NewScanner(resp.Body)
		for sc.Scan() {
			var ev struct {
				T   string
				Msg Message
			}
			if l, ok := strings.CutPrefix(sc.Text(), "data: "); ok && json.Unmarshal([]byte(l), &ev) == nil && ev.T == "msg" {
				got <- ev.Msg
			}
		}
	}()
	next := func() Message {
		select {
		case m := <-got:
			return m
		case <-time.After(3 * time.Second):
			t.Fatal("nothing came")
			return Message{}
		}
	}
	if m := next(); m.ID != first || m.Seq != one.Seq {
		t.Fatalf("%+v", m)
	}
	start := time.Now()
	r.send(`{"title":"two"}`)
	if m := next(); m.Title != "two" {
		t.Fatalf("%+v", m)
	}
	t.Logf("delivered in %s", time.Since(start))
	if c := r.call("DELETE", r.mgr.URL+"/v1/me", r.phone, "").code; c != 200 {
		t.Fatal(c)
	}
	select {
	case _, open := <-got:
		if open {
			t.Fatal("got a message after removal")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("a removed phone stayed connected")
	}
}

func TestWhoMayDoWhat(t *testing.T) {
	r := newRig(t, conf("http://127.0.0.1:1"))
	wtok, _ := r.st.PutWorker("other")
	for _, c := range []struct{ method, url, tok string }{
		{"GET", r.mgr.URL + "/v1/stream", ""}, {"GET", r.mgr.URL + "/v1/stream", wtok}, {"GET", r.mgr.URL + "/v1/workers", "ntfp_nope"},
		{"POST", r.mgr.URL + "/v1/worker/messages", r.phone}, {"GET", r.mgr.URL + "/v1/worker/stream", r.phone},
		{"POST", r.mgr.URL + "/v1/worker/results", ""}, {"POST", r.apps.URL + "/send", "wrong"}, {"POST", r.apps.URL + "/send", ""},
	} {
		if a := r.call(c.method, c.url, c.tok, "{}"); a.code != 401 {
			t.Errorf("%s %s: %d", c.method, c.url, a.code)
		}
	}
}

func TestPairingCodes(t *testing.T) {
	r := newRig(t, conf("http://127.0.0.1:1"))
	code, _ := r.st.NewCode(time.Minute)
	pair := func(c string) int { return r.call("POST", r.mgr.URL+"/v1/pair", "", `{"code":"`+c+`"}`).code }
	if pair(code) != 200 || pair(code) != 403 {
		t.Fatal("a code must work exactly once")
	}
	old, _ := r.st.NewCode(-time.Minute)
	if pair(old) != 403 {
		t.Fatal("an expired code worked")
	}
	for range 20 {
		pair("AAAAAAAA")
	}
	good, _ := r.st.NewCode(time.Minute)
	if pair(good) != 429 {
		t.Fatal("guessing isn't slowed down")
	}
}

func TestBadMessagesAreExplained(t *testing.T) {
	r := newRig(t, conf("http://127.0.0.1:1"))
	for body, want := range map[string]string{
		`{}`:                                      "title is missing",
		`{"title":"x","level":"loud"}`:            "level must be",
		`{"title":"x","actions":["reboot"]}`:      "no button called",
		`{"title":"x","actions":["pause"]}`:       "missing value",
		`{"title":"x","url":"javascript:x"}`:      "url must start",
		`{"title":"x","image":"aGVsbG8="}`:        "picture must be",
		`{"title":"x","actions":["stop","stop"]}`: "twice",
		`nope`: "not valid JSON",
	} {
		a := r.call("POST", r.apps.URL+"/send", key, body)
		if a.code != 400 || !strings.Contains(string(a.body), want) {
			t.Errorf("%s -> %d %s", body, a.code, a.body)
		}
	}
}

func TestPictureNeedsAPhone(t *testing.T) {
	r := newRig(t, conf("http://127.0.0.1:1"))
	id := r.send(`{"title":"x","image":"iVBORw0KGgo="}`)
	if m := r.until(id, state("open")); !m.Image {
		t.Fatal("no picture")
	}
	if a := r.call("GET", r.mgr.URL+"/v1/images/"+id, r.phone, ""); a.code != 200 || !strings.HasPrefix(string(a.body), "\x89PNG") {
		t.Fatal(a.code)
	}
	if a := r.call("GET", r.mgr.URL+"/v1/images/"+id, "", ""); a.code != 401 {
		t.Fatal(a.code)
	}
}

func TestTestMessage(t *testing.T) {
	r := newRig(t, conf("http://127.0.0.1:1"))
	r.call("POST", r.mgr.URL+"/v1/test", r.phone, "")
	l, _ := r.st.Since(0)
	if len(l) != 1 || r.act(l[0].ID, "ok") != 202 {
		t.Fatalf("%+v", l)
	}
	r.until(l[0].ID, state("done"))
}

func TestConfigMistakes(t *testing.T) {
	app := func(act string) string { return "apps: {a: {key: " + key + ", actions: {x: " + act + "}}}" }
	for y, want := range map[string]string{
		"apps: {a: {key: short}}":                              "at least 16",
		"apps: {a: {key: \"${NOTIFIED_TEST_MISSING}\"}}":       "not set",
		"apps: {a: {key: " + key + "}, b: {key: " + key + "}}": "same key",
		"apps: {a: {kye: " + key + "}}":                        "mistake",
		app("{label: X}"):                                      "either http or command",
		app("{label: X, http: {url: \"http://{{host}}/x\"}}"):  "can't be part of the address",
		app("{label: X, http: {url: \"http://a{{host}}\"}}"):   "can't be part of the address",
		app("{label: X, http: {url: \"file:///etc/passwd\"}}"): "full http",
		app("{label: X, command: [\"{{prog}}\"]}"):             "can't choose the program",
		app("{label: X, timeout: 60s, command: [\"true\"]}"):   "at most 25s",
		app("{http: {url: \"http://a/\"}}"):                    "needs a label",
	} {
		if _, err := ParseConfig([]byte(y)); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%s -> %v", y, err)
		}
	}
	t.Setenv("NOTIFIED_TEST_KEY", key)
	if c, err := ParseConfig([]byte("apps: {a: {key: \"${NOTIFIED_TEST_KEY}\"}}")); err != nil || c.Apps["a"].Key != key {
		t.Fatal(err)
	}
}

func TestCommandValuesStayValues(t *testing.T) {
	c, err := ParseConfig([]byte("apps: {a: {key: " + key + ", actions: {x: {label: X, done: ok, command: [test, \"{{v}}\", =, \"$(id); x\"]}}}}"))
	if err != nil {
		t.Fatal(err)
	}
	d := c.Apps["a"].Actions["x"]
	if r := d.run(nil, "A", map[string]string{"v": "$(id); x"}); !r.OK {
		t.Fatalf("%+v", r)
	}
	if r := d.run(nil, "A", map[string]string{"v": "-rf"}); r.OK || r.Retry {
		t.Fatalf("%+v", r)
	}
}

func TestRemovingFromTheCommandLineCutsThePhoneOff(t *testing.T) {
	path := filepath.Join(t.TempDir(), "m.db")
	st, _ := OpenStore(path)
	m := NewManager(st)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go m.Run(ctx)
	srv := httptest.NewServer(m.Handler())
	defer srv.Close()
	code, _ := st.NewCode(time.Minute)
	tok, _ := st.Pair(code, "phone")
	q, _ := http.NewRequest("GET", srv.URL+"/v1/stream", nil)
	q.Header.Set("Authorization", "Bearer "+tok)
	resp, err := http.DefaultClient.Do(q)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	gone := make(chan struct{})
	go func() { io.Copy(io.Discard, resp.Body); close(gone) }()
	time.Sleep(100 * time.Millisecond)
	cli, _ := OpenStore(path) // what "notified remove-phone" does
	if ok, err := cli.Remove("devices", "phone"); !ok || err != nil {
		t.Fatal(ok, err)
	}
	select {
	case <-gone:
	case <-time.After(6 * time.Second):
		t.Fatal("still connected")
	}
}

func TestStartsWithoutAnyPreparation(t *testing.T) {
	data, mounted := t.TempDir(), filepath.Join(t.TempDir(), "notified.yaml")
	path, err := FindConfig("", mounted, data)
	if err != nil {
		t.Fatal(err)
	}
	c, err := LoadConfig(path)
	if err != nil || len(c.Apps["home"].Key) != 48 {
		t.Fatal(c, err)
	}
	if fi, _ := os.Stat(path); fi.Mode().Perm() != 0o600 {
		t.Fatal("others can read the key", fi.Mode())
	}
	first, _ := os.ReadFile(path)
	if again, _ := FindConfig("", mounted, data); again != path {
		t.Fatal(again)
	}
	if b, _ := os.ReadFile(path); string(b) != string(first) {
		t.Fatal("the file was overwritten")
	}
	os.WriteFile(mounted, nil, 0o600)
	if p, _ := FindConfig("", mounted, data); p != mounted {
		t.Fatal("a mounted file must win", p)
	}
	if p, _ := FindConfig("/set/by/hand.yaml", mounted, data); p != "/set/by/hand.yaml" {
		t.Fatal(p)
	}
}
