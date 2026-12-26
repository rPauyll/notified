package main

import (
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"time"

	_ "modernc.org/sqlite"
)

// Message is what a phone sees. The tickets behind the buttons never leave the servers.
type Message struct {
	ID      string   `json:"id"`
	Seq     int64    `json:"seq"`
	App     string   `json:"app"`
	AppName string   `json:"app_name"`
	Title   string   `json:"title"`
	Body    string   `json:"body"`
	Level   string   `json:"level"`
	URL     string   `json:"url,omitempty"`
	Image   bool     `json:"image"`
	Actions []Action `json:"actions"`
	State   string   `json:"state"` // open | working | done | failed
	Note    string   `json:"note"`  // what happened after a tap: "Restarted", "Couldn't reach Backups"
	Created int64    `json:"created"`
	Expires int64    `json:"expires"` // the buttons stop working then
}

type Action struct {
	ID       string `json:"id"`
	Label    string `json:"label"`
	Style    string `json:"style,omitempty"`   // "" | danger
	Confirm  string `json:"confirm,omitempty"` // a question the phone asks first
	Working  string `json:"working,omitempty"`
	KeepOpen bool   `json:"keep_open,omitempty"` // the other buttons stay after this one succeeded
	Ticket   string `json:"ticket,omitempty"`
}

// Incoming is one message on its way from a worker to the manager.
type Incoming struct {
	ID      string   `json:"id"`
	App     string   `json:"app"`
	AppName string   `json:"app_name"`
	Title   string   `json:"title"`
	Body    string   `json:"body"`
	Level   string   `json:"level"`
	URL     string   `json:"url"`
	Image   []byte   `json:"image,omitempty"`
	Actions []Action `json:"actions"`
	Created int64    `json:"created"`
	Expires int64    `json:"expires"`
}

type Command struct {
	ID     string `json:"id"`
	Action string `json:"action"`
	Ticket string `json:"ticket"`
}

type Result struct {
	ID    string `json:"id"`
	OK    bool   `json:"ok"`
	Retry bool   `json:"retry"` // nothing happened, so the button may be pressed again
	Note  string `json:"note"`
}

type Worker struct {
	Name     string `json:"name"`
	LastSeen int64  `json:"last_seen"`
}

var (
	errGone    = errors.New("gone")
	errBusy    = errors.New("already answered")
	errExpired = errors.New("expired")
)

const managerSchema = `
CREATE TABLE IF NOT EXISTS devices(id TEXT PRIMARY KEY, name TEXT NOT NULL, token TEXT NOT NULL UNIQUE, created INT NOT NULL, last_seen INT NOT NULL);
CREATE TABLE IF NOT EXISTS workers(id TEXT PRIMARY KEY, name TEXT NOT NULL UNIQUE, token TEXT NOT NULL UNIQUE, created INT NOT NULL, last_seen INT NOT NULL);
CREATE TABLE IF NOT EXISTS codes(code TEXT PRIMARY KEY, expires INT NOT NULL);
CREATE TABLE IF NOT EXISTS messages(id TEXT PRIMARY KEY, seq INT NOT NULL, worker TEXT NOT NULL, app TEXT NOT NULL, app_name TEXT NOT NULL,
  title TEXT NOT NULL, body TEXT NOT NULL, level TEXT NOT NULL, url TEXT NOT NULL, actions TEXT NOT NULL, state TEXT NOT NULL, note TEXT NOT NULL,
  created INT NOT NULL, expires INT NOT NULL);
CREATE INDEX IF NOT EXISTS messages_seq ON messages(seq);
CREATE TABLE IF NOT EXISTS images(id TEXT PRIMARY KEY, data BLOB NOT NULL);
CREATE TABLE IF NOT EXISTS commands(id TEXT PRIMARY KEY, message TEXT NOT NULL, worker TEXT NOT NULL, action TEXT NOT NULL, ticket TEXT NOT NULL,
  state TEXT NOT NULL, created INT NOT NULL);
CREATE TABLE IF NOT EXISTS counter(n INT NOT NULL);
INSERT INTO counter SELECT 0 WHERE NOT EXISTS (SELECT 1 FROM counter);
`

type Store struct {
	db *sql.DB
	mu sync.Mutex
	// changed is closed and replaced whenever something new is there to stream.
	changed chan struct{}
}

func openDB(path, schema string) (*sql.DB, error) {
	db, err := sql.Open("sqlite", "file:"+path+"?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)&_txlock=immediate")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if _, err = db.Exec(schema); err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

func OpenStore(path string) (*Store, error) {
	db, err := openDB(path, managerSchema)
	if err != nil {
		return nil, err
	}
	return &Store{db: db, changed: make(chan struct{})}, nil
}

func (s *Store) wait() <-chan struct{} { s.mu.Lock(); defer s.mu.Unlock(); return s.changed }
func (s *Store) poke()                 { s.mu.Lock(); close(s.changed); s.changed = make(chan struct{}); s.mu.Unlock() }

func randomToken(prefix string) string {
	b := make([]byte, 32)
	rand.Read(b)
	return prefix + base64.RawURLEncoding.EncodeToString(b)
}

func hashToken(t string) string { h := sha256.Sum256([]byte(t)); return hex.EncodeToString(h[:]) }

const codeAlphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ" // 32 letters, none that look alike

func (s *Store) NewCode(ttl time.Duration) (string, error) {
	b := make([]byte, 8)
	rand.Read(b)
	for i := range b {
		b[i] = codeAlphabet[b[i]%32]
	}
	_, err := s.db.Exec("INSERT INTO codes VALUES(?,?)", hashToken(string(b)), time.Now().Add(ttl).Unix())
	return string(b), err
}

// Pair trades a one-time code for a phone's own token.
func (s *Store) Pair(code, name string) (string, error) {
	code = strings.ToUpper(strings.NewReplacer("-", "", " ", "").Replace(code))
	r, err := s.db.Exec("DELETE FROM codes WHERE code=? AND expires>?", hashToken(code), time.Now().Unix())
	if err != nil {
		return "", err
	}
	if n, _ := r.RowsAffected(); n == 0 {
		return "", errGone
	}
	tok, now := randomToken("ntfp_"), time.Now().Unix()
	_, err = s.db.Exec("INSERT INTO devices VALUES(?,?,?,?,?)", randomToken("")[:12], name, hashToken(tok), now, now)
	return tok, err
}

// PutWorker makes a worker, or gives an existing one a new token (the old one stops working).
func (s *Store) PutWorker(name string) (string, error) {
	tok, now := randomToken("ntfw_"), time.Now().Unix()
	_, err := s.db.Exec("INSERT INTO workers VALUES(?,?,?,?,0) ON CONFLICT(name) DO UPDATE SET token=excluded.token", randomToken("")[:12], name, hashToken(tok), now)
	return tok, err
}

// Who finds the owner of a token in "devices" or "workers" and notes that it was here.
func (s *Store) Who(table, token string) (id string, ok bool) {
	h := hashToken(token)
	if s.db.QueryRow("SELECT id FROM "+table+" WHERE token=?", h).Scan(&id) != nil {
		return "", false
	}
	s.db.Exec("UPDATE "+table+" SET last_seen=? WHERE id=?", time.Now().Unix(), id)
	return id, true
}

func (s *Store) Remove(table, idOrName string) (bool, error) {
	r, err := s.db.Exec("DELETE FROM "+table+" WHERE id=? OR name=?", idOrName, idOrName)
	if err != nil {
		return false, err
	}
	n, _ := r.RowsAffected()
	s.poke()
	return n > 0, nil
}

func (s *Store) List(table string) ([][3]string, error) {
	rows, err := s.db.Query("SELECT id,name,last_seen FROM " + table + " ORDER BY name")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out [][3]string
	for rows.Next() {
		var id, name string
		var seen int64
		if err := rows.Scan(&id, &name, &seen); err != nil {
			return nil, err
		}
		when := "never"
		if seen > 0 {
			when = time.Unix(seen, 0).Format("2006-01-02 15:04")
		}
		out = append(out, [3]string{id, name, when})
	}
	return out, rows.Err()
}

func (s *Store) Workers() ([]Worker, error) {
	rows, err := s.db.Query("SELECT name,last_seen FROM workers ORDER BY name")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Worker{}
	for rows.Next() {
		var w Worker
		if err := rows.Scan(&w.Name, &w.LastSeen); err != nil {
			return nil, err
		}
		out = append(out, w)
	}
	return out, rows.Err()
}

// version changes when another program wrote to the database.
func (s *Store) version() (n int64) {
	s.db.QueryRow("PRAGMA data_version").Scan(&n)
	return
}

// Now is the number of the latest change.
func (s *Store) Now() (n int64) {
	s.db.QueryRow("SELECT n FROM counter").Scan(&n)
	return
}

func nextSeq(tx *sql.Tx) (n int64, err error) {
	err = tx.QueryRow("UPDATE counter SET n=n+1 RETURNING n").Scan(&n)
	return
}

func (s *Store) tx(f func(*sql.Tx) error) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := f(tx); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	s.poke()
	return nil
}

// Add stores a message. Sending the same id again changes nothing, so a worker can safely retry.
func (s *Store) Add(worker string, m Incoming) error {
	acts, _ := json.Marshal(m.Actions)
	return s.tx(func(tx *sql.Tx) error {
		var n int
		if err := tx.QueryRow("SELECT count(*) FROM messages WHERE id=?", m.ID).Scan(&n); err != nil || n > 0 {
			return err
		}
		seq, err := nextSeq(tx)
		if err != nil {
			return err
		}
		if len(m.Image) > 0 {
			if _, err := tx.Exec("INSERT INTO images VALUES(?,?)", m.ID, m.Image); err != nil {
				return err
			}
		}
		_, err = tx.Exec("INSERT INTO messages VALUES(?,?,?,?,?,?,?,?,?,?,'open','',?,?)",
			m.ID, seq, worker, m.App, m.AppName, m.Title, m.Body, m.Level, m.URL, string(acts), m.Created, m.Expires)
		return err
	})
}

// Since gives messages changed after seq, oldest first, at most the newest 200.
func (s *Store) Since(seq int64) ([]Message, error) {
	rows, err := s.db.Query(`SELECT * FROM (SELECT m.id,seq,app,app_name,title,body,level,url,actions,state,note,created,expires,
		EXISTS(SELECT 1 FROM images i WHERE i.id=m.id) FROM messages m WHERE seq>? ORDER BY seq DESC LIMIT 200) ORDER BY seq`, seq)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Message
	for rows.Next() {
		var m Message
		var acts string
		if err := rows.Scan(&m.ID, &m.Seq, &m.App, &m.AppName, &m.Title, &m.Body, &m.Level, &m.URL, &acts, &m.State, &m.Note, &m.Created, &m.Expires, &m.Image); err != nil {
			return nil, err
		}
		m.Actions = []Action{}
		json.Unmarshal([]byte(acts), &m.Actions)
		for i := range m.Actions {
			m.Actions[i].Ticket = ""
		}
		out = append(out, m)
	}
	return out, rows.Err()
}

func (s *Store) Image(id string) (b []byte, err error) {
	err = s.db.QueryRow("SELECT data FROM images WHERE id=?", id).Scan(&b)
	return
}

// Act is a tap on a button. Only one tap wins, also when two phones tap at once.
func (s *Store) Act(message, action string) error {
	return s.tx(func(tx *sql.Tx) error {
		var worker, acts, state string
		var expires int64
		if tx.QueryRow("SELECT worker,actions,state,expires FROM messages WHERE id=?", message).Scan(&worker, &acts, &state, &expires) != nil {
			return errGone
		}
		if state != "open" && state != "failed" {
			return errBusy
		}
		if time.Now().Unix() >= expires {
			return errExpired
		}
		var list []Action
		json.Unmarshal([]byte(acts), &list)
		var a *Action
		for i := range list {
			if list[i].ID == action {
				a = &list[i]
			}
		}
		if a == nil {
			return errGone
		}
		seq, err := nextSeq(tx)
		if err != nil {
			return err
		}
		if worker == "" { // the test message: nothing to run, the round trip is the test
			_, err = tx.Exec("UPDATE messages SET seq=?,state='done',note='Buttons work' WHERE id=?", seq, message)
			return err
		}
		if _, err = tx.Exec("UPDATE messages SET seq=?,state='working',note=? WHERE id=?", seq, a.Working, message); err != nil {
			return err
		}
		_, err = tx.Exec("INSERT INTO commands VALUES(?,?,?,?,?,'queued',?)", randomToken("")[:16], message, worker, action, a.Ticket, time.Now().Unix())
		return err
	})
}

// TakeCommands hands each queued command to the worker's stream once.
func (s *Store) TakeCommands(worker string) ([]Command, error) {
	rows, err := s.db.Query("UPDATE commands SET state='sent' WHERE worker=? AND state='queued' RETURNING id,action,ticket", worker)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Command
	for rows.Next() {
		var c Command
		if err := rows.Scan(&c.ID, &c.Action, &c.Ticket); err != nil {
			return nil, err
		}
		out = append(out, c)
	}
	return out, rows.Err()
}

func finish(tx *sql.Tx, cmd, message, action string, r Result) error {
	if _, err := tx.Exec("UPDATE commands SET state='done' WHERE id=?", cmd); err != nil {
		return err
	}
	var acts string
	if err := tx.QueryRow("SELECT actions FROM messages WHERE id=?", message).Scan(&acts); err != nil {
		return err
	}
	var list, left []Action
	json.Unmarshal([]byte(acts), &list)
	keep := false
	for _, a := range list {
		if a.ID != action {
			left = append(left, a)
		} else {
			keep = a.KeepOpen
		}
	}
	state := "done"
	switch {
	case r.OK && keep && len(left) > 0:
		state = "open"
	case r.OK:
		left = nil
	case r.Retry:
		state, left = "failed", list
	default:
		state = "failed" // it may have happened: this button is spent, the others stay
	}
	if left == nil {
		left = []Action{}
	}
	b, _ := json.Marshal(left)
	seq, err := nextSeq(tx)
	if err != nil {
		return err
	}
	_, err = tx.Exec("UPDATE messages SET seq=?,state=?,note=?,actions=? WHERE id=?", seq, state, r.Note, string(b), message)
	return err
}

// Finish records what a worker reports. A report for another worker's command, or a late one, is ignored.
func (s *Store) Finish(worker string, r Result) error {
	return s.tx(func(tx *sql.Tx) error {
		var message, action string
		if tx.QueryRow("SELECT message,action FROM commands WHERE id=? AND worker=? AND state IN ('sent','late')", r.ID, worker).Scan(&message, &action) != nil {
			return errGone
		}
		return finish(tx, r.ID, message, action, r)
	})
}

// GiveUp answers taps nobody answered in time. A command that was never handed over is cancelled for good;
// one that was may still have run, so the phone says so instead of guessing.
func (s *Store) GiveUp(after time.Duration) error {
	type late struct{ id, message, action, state, app string }
	rows, err := s.db.Query(`SELECT c.id,c.message,c.action,c.state,m.app_name FROM commands c JOIN messages m ON m.id=c.message
		WHERE c.state IN ('queued','sent') AND c.created<=?`, time.Now().Add(-after).Unix())
	if err != nil {
		return err
	}
	var all []late
	for rows.Next() {
		var l late
		if err := rows.Scan(&l.id, &l.message, &l.action, &l.state, &l.app); err != nil {
			rows.Close()
			return err
		}
		all = append(all, l)
	}
	rows.Close()
	for _, l := range all {
		err := s.tx(func(tx *sql.Tx) error {
			// the state may have moved on since the list was made
			r, err := tx.Exec("UPDATE commands SET state='giving-up' WHERE id=? AND state=?", l.id, l.state)
			if err != nil {
				return err
			}
			if n, _ := r.RowsAffected(); n == 0 {
				return nil
			}
			if l.state == "queued" {
				return finish(tx, l.id, l.message, l.action, Result{Retry: true, Note: "Couldn't reach " + l.app + ". Nothing was done."})
			}
			if err := finish(tx, l.id, l.message, l.action, Result{Note: "No answer from " + l.app + ". Check it yourself."}); err != nil {
				return err
			}
			_, err = tx.Exec("UPDATE commands SET state='late' WHERE id=?", l.id) // a late answer still corrects the message
			return err
		})
		if err != nil {
			return err
		}
	}
	return nil
}

// Tidy forgets old things: pictures after a week, messages after a month.
func (s *Store) Tidy() error {
	now := time.Now()
	month, week := now.AddDate(0, 0, -30).Unix(), now.AddDate(0, 0, -7).Unix()
	for _, q := range []struct {
		sql string
		arg int64
	}{
		{"DELETE FROM messages WHERE created<?", month},
		{"DELETE FROM images WHERE id IN (SELECT id FROM messages WHERE created<?)", week},
		{"DELETE FROM images WHERE id NOT IN (SELECT id FROM messages) AND ?>0", 1},
		{"DELETE FROM commands WHERE created<?", week},
		{"DELETE FROM codes WHERE expires<?", now.Unix()},
	} {
		if _, err := s.db.Exec(q.sql, q.arg); err != nil {
			return err
		}
	}
	return nil
}
