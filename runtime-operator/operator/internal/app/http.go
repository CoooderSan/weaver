package app

import (
	"context"
	"net/http"
	"time"
)

// HTTPServer serves health, debug lock.changed, and builder pin reports.
// Not leader-gated: Job create is idempotent. Event poll is leader-only.
type HTTPServer struct {
	Addr    string
	Handler http.Handler
}

func (s *HTTPServer) Start(ctx context.Context) error {
	srv := &http.Server{Addr: s.Addr, Handler: s.Handler, ReadHeaderTimeout: 10 * time.Second}
	errCh := make(chan error, 1)
	go func() { errCh <- srv.ListenAndServe() }()
	select {
	case <-ctx.Done():
		shutCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutCtx)
		err := <-errCh
		if err == http.ErrServerClosed {
			return nil
		}
		return err
	case err := <-errCh:
		if err == http.ErrServerClosed {
			return nil
		}
		return err
	}
}

func (s *HTTPServer) NeedLeaderElection() bool { return false }
