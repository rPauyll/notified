// Notified: clean notifications from your own server, with buttons that work.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"

	qrcode "github.com/skip2/go-qrcode"
)

const usage = `Notified - clean notifications from your own server, with buttons that work.

  notified                 everything in one: phones on :8080, your apps on :8081
  notified manager         only the part phones talk to (:8080)
  notified worker          only the part next to your apps (:8081)

  notified pair [address]  show a QR code to connect a phone (works once, for 10 minutes)
  notified phones          list phones            notified remove-phone <id>
  notified add-worker <name>   make a token for a worker elsewhere
  notified workers         list workers           notified remove-worker <name>
  notified check           check the config file

Settings (environment):
  NOTIFIED_URL       address phones use, e.g. https://notified.example.com
  NOTIFIED_DATA      folder for the database and config  (default /var/lib/notified, on Windows %AppData%\Notified, in Docker /data)
  NOTIFIED_CONFIG    apps and buttons                 (default /config/notified.yaml, else one is made in the data folder)
  NOTIFIED_MANAGER, NOTIFIED_TOKEN    for "notified worker": the manager's address and this worker's token
  NOTIFIED_LISTEN, NOTIFIED_APPS_LISTEN    (default :8080 and :8081)
`

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

// defaultData is where a plain install keeps its files. The Docker image sets NOTIFIED_DATA=/data instead.
func defaultData() string {
	if runtime.GOOS == "windows" {
		if dir, err := os.UserConfigDir(); err == nil {
			return filepath.Join(dir, "Notified")
		}
	}
	return "/var/lib/notified"
}

func main() {
	log.SetFlags(log.LstdFlags | log.LUTC)
	flag.Usage = func() { fmt.Print(usage) }
	flag.Parse()
	if err := run(flag.Arg(0), flag.Arg(1)); err != nil {
		fmt.Fprintln(os.Stderr, "notified:", err)
		if runtime.GOOS == "windows" && flag.NArg() == 0 { // started with a double-click: keep the window open
			fmt.Fprintln(os.Stderr, "Press Enter to close.")
			fmt.Scanln()
		}
		os.Exit(1)
	}
}

func run(cmd, arg string) error {
	data := env("NOTIFIED_DATA", defaultData())
	if cmd != "help" && cmd != "health" {
		if err := os.MkdirAll(data, 0o700); err != nil {
			return fmt.Errorf("can't make the data folder: %w", err)
		}
	}
	cfgPath := ""
	mounted := "/config/notified.yaml" // the folder people mount in Docker
	if runtime.GOOS == "windows" {
		mounted = "" // there it would mean C:\config, which any user of the PC can make
	}
	switch cmd {
	case "", "all", "worker", "check":
		var err error
		if cfgPath, err = FindConfig(os.Getenv("NOTIFIED_CONFIG"), mounted, data); err != nil {
			return fmt.Errorf("no config file, and can't make one: %w", err)
		}
		log.Printf("apps and buttons: %s", cfgPath)
	}
	open := func() (*Store, error) { return OpenStore(filepath.Join(data, "notified.db")) }
	switch cmd {
	case "", "all", "manager":
		st, err := open()
		if err != nil {
			return fmt.Errorf("can't open the database in %s: %w", data, err)
		}
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		m := NewManager(st)
		go m.Run(ctx)
		listen := env("NOTIFIED_LISTEN", ":8080")
		ln, err := net.Listen("tcp", listen)
		if err != nil {
			return err
		}
		errs := make(chan error, 2)
		go serve(ctx, ln, m.Handler(), errs)
		log.Printf("phones can connect on %s", listen)
		if phones, _ := st.List("devices"); len(phones) == 0 {
			log.Printf("no phone yet: run \"notified pair\" to connect one")
		}
		if cmd != "manager" {
			tok, err := st.PutWorker("this server")
			if err != nil {
				return err
			}
			_, port, _ := net.SplitHostPort(ln.Addr().String())
			if err := startWorker(ctx, cfgPath, data, "http://127.0.0.1:"+port, tok, errs); err != nil {
				return err
			}
		}
		return waitFor(ctx, errs)
	case "worker":
		manager, tok := os.Getenv("NOTIFIED_MANAGER"), os.Getenv("NOTIFIED_TOKEN")
		if manager == "" || tok == "" {
			return errors.New("a worker needs NOTIFIED_MANAGER and NOTIFIED_TOKEN (make the token on the manager: notified add-worker <name>)")
		}
		u, err := url.Parse(manager)
		if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
			return errors.New("NOTIFIED_MANAGER must be a full address like https://notified.example.com")
		}
		if u.Scheme == "http" {
			log.Printf("warning: the manager's address is http, so the token travels unencrypted. Fine at home, not over the internet.")
		}
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		errs := make(chan error, 1)
		if err := startWorker(ctx, cfgPath, data, manager, tok, errs); err != nil {
			return err
		}
		return waitFor(ctx, errs)
	case "check":
		c, err := LoadConfig(cfgPath)
		if err != nil {
			return err
		}
		for id, a := range c.Apps {
			fmt.Printf("%s (%s): %d buttons\n", a.Name, id, len(a.Actions))
		}
		return nil
	case "health":
		addr := env("NOTIFIED_LISTEN", ":8080")
		if os.Getenv("NOTIFIED_TOKEN") != "" {
			addr = env("NOTIFIED_APPS_LISTEN", ":8081")
		}
		_, port, err := net.SplitHostPort(addr)
		if err != nil {
			return err
		}
		c := http.Client{Timeout: 4 * time.Second}
		r, err := c.Get("http://127.0.0.1:" + port + "/healthz")
		if err != nil {
			return err
		}
		r.Body.Close()
		if r.StatusCode != 200 {
			return fmt.Errorf("answered %d", r.StatusCode)
		}
		return nil
	case "pair", "phones", "remove-phone", "add-worker", "workers", "remove-worker":
		st, err := open()
		if err != nil {
			return err
		}
		return manage(st, cmd, arg)
	case "help":
		fmt.Print(usage)
		return nil
	}
	fmt.Print(usage)
	return fmt.Errorf("unknown command %q", cmd)
}

func manage(st *Store, cmd, arg string) error {
	switch cmd {
	case "pair":
		base := strings.TrimRight(env("NOTIFIED_URL", arg), "/")
		if u, err := url.Parse(base); err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
			return errors.New("add the address phones use, like: notified pair http://192.0.2.10:8080 (or set NOTIFIED_URL)")
		}
		code, err := st.NewCode(10 * time.Minute)
		if err != nil {
			return err
		}
		q, err := qrcode.New(base+"/pair#"+code, qrcode.Medium)
		if err != nil {
			return err
		}
		fmt.Println(q.ToSmallString(false))
		fmt.Printf("Scan this in the Notified app. Or type it in:\n\n  Server  %s\n  Code    %s-%s\n\nIt works once, for 10 minutes.\n", base, code[:4], code[4:])
	case "add-worker":
		if name := clip(arg, 40); name != "" {
			tok, err := st.PutWorker(name)
			if err != nil {
				return err
			}
			fmt.Printf("Token for worker %q (shown once, any older one stopped working):\n\n  NOTIFIED_TOKEN=%s\n", name, tok)
			return nil
		}
		return errors.New("give the worker a name: notified add-worker garage")
	case "phones", "workers":
		table := map[string]string{"phones": "devices", "workers": "workers"}[cmd]
		list, err := st.List(table)
		if err != nil {
			return err
		}
		if len(list) == 0 {
			fmt.Println("none yet")
		}
		for _, x := range list {
			fmt.Printf("%s  %-24s last seen %s\n", x[0], x[1], x[2])
		}
	case "remove-phone", "remove-worker":
		table := map[string]string{"remove-phone": "devices", "remove-worker": "workers"}[cmd]
		if arg == "" {
			return errors.New("say which one")
		}
		ok, err := st.Remove(table, arg)
		if err != nil {
			return err
		}
		if !ok {
			return errors.New("not found")
		}
		fmt.Println("removed")
	}
	return nil
}

func startWorker(ctx context.Context, cfgPath, data, manager, tok string, errs chan error) error {
	cfg, err := LoadConfig(cfgPath)
	if errors.Is(err, os.ErrNotExist) {
		log.Printf("no config file at %s yet, so no app can send messages", cfgPath)
		cfg, err = &Config{}, nil
	}
	if err != nil {
		return err
	}
	w, err := NewWorker(cfg, filepath.Join(data, "worker.db"), manager, tok)
	if err != nil {
		return err
	}
	listen := env("NOTIFIED_APPS_LISTEN", ":8081")
	ln, err := net.Listen("tcp", listen)
	if err != nil {
		return err
	}
	go serve(ctx, ln, w.Handler(), errs)
	go w.Run(ctx)
	log.Printf("%d apps can send on %s", len(cfg.Apps), listen)
	return nil
}

func serve(ctx context.Context, ln net.Listener, h http.Handler, errs chan error) {
	s := &http.Server{Handler: h, ReadHeaderTimeout: 10 * time.Second, ReadTimeout: 60 * time.Second, IdleTimeout: 2 * time.Minute, MaxHeaderBytes: 16 << 10,
		BaseContext: func(net.Listener) context.Context { return ctx }} // streams end when we stop
	go func() {
		<-ctx.Done()
		c, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		s.Shutdown(c)
	}()
	if err := s.Serve(ln); !errors.Is(err, http.ErrServerClosed) {
		errs <- err
	}
}

func waitFor(ctx context.Context, errs chan error) error {
	select {
	case err := <-errs:
		return err
	case <-ctx.Done():
		time.Sleep(300 * time.Millisecond)
		return nil
	}
}
