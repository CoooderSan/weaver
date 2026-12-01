package weaver

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
)

type Client struct {
	BaseURL   string
	Token     string
	RuntimeID string
	HTTP      *http.Client
}

func JoinURL(base, p string) string {
	return strings.TrimRight(base, "/") + "/" + strings.TrimLeft(p, "/")
}

func (c *Client) Latest(ctx context.Context) (contract.LockfileLatest, error) {
	var out contract.LockfileLatest
	body, err := c.do(ctx, http.MethodGet, "/internal/v1/lockfiles/latest", nil)
	if err != nil {
		return out, err
	}
	if err := json.Unmarshal(body, &out); err != nil {
		return out, fmt.Errorf("decode lockfiles/latest: %w", err)
	}
	if !contract.ValidDigest(out.StateDigest) {
		return out, fmt.Errorf("latest stateDigest %q is invalid", out.StateDigest)
	}
	return out, nil
}

func (c *Client) Events(ctx context.Context, after int64) ([]contract.LockfileEvent, error) {
	path := "/internal/v1/lockfiles/events?after=" + strconv.FormatInt(after, 10)
	body, err := c.do(ctx, http.MethodGet, path, nil)
	if err != nil {
		return nil, err
	}
	var list contract.LockfileEventList
	if err := json.Unmarshal(body, &list); err != nil {
		return nil, fmt.Errorf("decode lockfiles/events: %w", err)
	}
	if list.Items == nil {
		return []contract.LockfileEvent{}, nil
	}
	return list.Items, nil
}

func (c *Client) ReportBuild(ctx context.Context, req contract.LockfileBuildRequest) error {
	raw, err := json.Marshal(req)
	if err != nil {
		return err
	}
	_, err = c.do(ctx, http.MethodPost, "/internal/v1/lockfiles/builds", raw)
	return err
}

func (c *Client) do(ctx context.Context, method, rel string, raw []byte) ([]byte, error) {
	u, err := url.Parse(JoinURL(c.BaseURL, rel))
	if err != nil {
		return nil, err
	}
	var body io.Reader
	if raw != nil {
		body = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, u.String(), body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+c.Token)
	req.Header.Set(contract.HeaderRuntimeID, c.RuntimeID)
	req.Header.Set("Accept", "application/json")
	if raw != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := c.http().Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(io.LimitReader(resp.Body, 32<<20))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		msg := strings.TrimSpace(string(b))
		if len(msg) > 256 {
			msg = msg[:256]
		}
		if msg == "" {
			return nil, fmt.Errorf("%s %s: %s", method, u.Path, resp.Status)
		}
		return nil, fmt.Errorf("%s %s: %s: %s", method, u.Path, resp.Status, msg)
	}
	return b, nil
}

func (c *Client) http() *http.Client {
	if c.HTTP != nil {
		return c.HTTP
	}
	return &http.Client{Timeout: 15 * time.Second}
}
