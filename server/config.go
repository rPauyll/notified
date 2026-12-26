package main

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

// Config is the worker's file: which apps may send, and what their buttons do.
type Config struct {
	Apps map[string]*App `yaml:"apps"`
}

type App struct {
	Name    string                `yaml:"name"`
	Key     string                `yaml:"key"`
	Actions map[string]*ActionDef `yaml:"actions"`
}

type ActionDef struct {
	Label    string        `yaml:"label"`
	Style    string        `yaml:"style"`
	Confirm  string        `yaml:"confirm"`
	Working  string        `yaml:"working"`
	Done     string        `yaml:"done"`
	KeepOpen bool          `yaml:"keep_open"`
	Expires  time.Duration `yaml:"expires"`
	Timeout  time.Duration `yaml:"timeout"`
	HTTP     *HTTPDef      `yaml:"http"`
	Command  []string      `yaml:"command"`
}

type HTTPDef struct {
	Method  string            `yaml:"method"`
	URL     string            `yaml:"url"`
	Headers map[string]string `yaml:"headers"`
	Body    string            `yaml:"body"`
}

var (
	envRef   = regexp.MustCompile(`\$\{([A-Za-z_][A-Za-z0-9_]*)\}`)
	paramRef = regexp.MustCompile(`\{\{\s*([A-Za-z0-9_]+)\s*\}\}`)
)

const starter = `# Which apps may send, and what their buttons do. Nothing outside this file can ever be run.
# Changed something? Check it with "notified check", then restart Notified. All options: the README on GitHub.
apps:
  home:
    name: Home            # shown on the phone
    key: %s
    actions:
      # lights:
      #   label: Lights off
      #   http: {url: "http://192.0.2.10/lights/off"}
`

// FindConfig picks the config file. Without one it writes a starter file with its own random key into the data folder,
// so Notified runs without any preparation. A path set by hand must exist.
func FindConfig(set, mounted, data string) (string, error) {
	if set != "" {
		return set, nil
	}
	if mounted != "" {
		if _, err := os.Stat(mounted); err == nil {
			return mounted, nil
		}
	}
	path := filepath.Join(data, "notified.yaml")
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		return path, err
	}
	b := make([]byte, 24)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return path, os.WriteFile(path, fmt.Appendf(nil, starter, hex.EncodeToString(b)), 0o600)
}

func LoadConfig(path string) (*Config, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	return ParseConfig(b)
}

func ParseConfig(b []byte) (*Config, error) {
	var c Config
	d := yaml.NewDecoder(bytes.NewReader(b))
	d.KnownFields(true) // a typo is an error, not a button that silently does nothing
	if err := d.Decode(&c); err != nil {
		return nil, fmt.Errorf("the config file has a mistake: %w", err)
	}
	var missing []string
	env := func(s *string) {
		*s = envRef.ReplaceAllStringFunc(*s, func(m string) string {
			v, ok := os.LookupEnv(m[2 : len(m)-1])
			if !ok || v == "" {
				missing = append(missing, m)
			}
			return v
		})
	}
	keys := map[string]string{}
	for id, a := range c.Apps {
		if a == nil || !idShape.MatchString(id) {
			return nil, fmt.Errorf("app %q: use letters, digits, - and _ for its name, and give it a key", id)
		}
		env(&a.Key)
		if a.Name == "" {
			a.Name = id
		}
		for aid, x := range a.Actions {
			where := id + "." + aid
			if x == nil || !idShape.MatchString(aid) || x.Label == "" {
				return nil, fmt.Errorf("%s: needs a label (and a name of letters, digits, - and _)", where)
			}
			if x.Style != "" && x.Style != "danger" {
				return nil, fmt.Errorf("%s: style can only be danger", where)
			}
			if (x.HTTP == nil) == (len(x.Command) == 0) {
				return nil, fmt.Errorf("%s: give it either http or command", where)
			}
			if x.Working == "" {
				x.Working = "Working…"
			}
			if x.Done == "" {
				x.Done = "Done"
			}
			if x.Expires <= 0 {
				x.Expires = 2 * time.Hour
			}
			if x.Timeout <= 0 {
				x.Timeout = 15 * time.Second
			}
			if x.Timeout > 25*time.Second {
				return nil, fmt.Errorf("%s: timeout can be at most 25s, the phone stops waiting after 30s", where)
			}
			if h := x.HTTP; h != nil {
				env(&h.URL)
				env(&h.Body)
				for k, v := range h.Headers {
					env(&v)
					h.Headers[k] = v
					if paramRef.MatchString(v) {
						return nil, fmt.Errorf("%s: {{…}} can't be used in headers", where)
					}
				}
				if h.Method == "" {
					h.Method = "POST"
				}
				u, err := url.Parse(paramRef.ReplaceAllString(h.URL, "x"))
				if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
					return nil, fmt.Errorf("%s: url must be a full http:// or https:// address", where)
				}
				// a message may fill in part of the path, never choose which machine is called
				if i := strings.Index(h.URL, "{{"); i >= 0 {
					rest := h.URL[strings.Index(h.URL, "://")+3:]
					if j := strings.IndexAny(rest, "/?"); j < 0 || strings.Contains(rest[:j], "{{") {
						return nil, fmt.Errorf("%s: {{…}} can't be part of the address, only of what follows it", where)
					}
				}
			} else if paramRef.MatchString(x.Command[0]) {
				return nil, fmt.Errorf("%s: {{…}} can't choose the program", where)
			}
		}
	}
	if len(missing) > 0 {
		return nil, fmt.Errorf("these settings are used in the config but not set: %s", strings.Join(missing, ", "))
	}
	for id, a := range c.Apps {
		if len(a.Key) < 16 {
			return nil, fmt.Errorf("app %q: its key must be at least 16 characters (make one with: openssl rand -hex 24)", id)
		}
		if other, dup := keys[a.Key]; dup {
			return nil, fmt.Errorf("apps %q and %q have the same key", other, id)
		}
		keys[a.Key] = id
	}
	return &c, nil
}

var errParam = errors.New("missing value")

// fill puts a message's values into a template. escape keeps a value from becoming anything but a value.
func fill(tpl string, params map[string]string, escape func(string) string) (string, error) {
	var err error
	out := paramRef.ReplaceAllStringFunc(tpl, func(m string) string {
		v, ok := params[paramRef.FindStringSubmatch(m)[1]]
		if !ok {
			err = fmt.Errorf("%w: %s", errParam, m)
		}
		return escape(v)
	})
	return out, err
}
