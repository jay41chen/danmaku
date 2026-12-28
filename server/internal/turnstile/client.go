// Package turnstile 向 Cloudflare Turnstile 驗證 client 送來的 captcha token。
package turnstile

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"
)

const (
	// DefaultVerifyURL 是正式的 siteverify 位址。
	DefaultVerifyURL = "https://challenges.cloudflare.com/turnstile/v0/siteverify"

	// verifyTimeout 是一次驗證最多花的時間。
	verifyTimeout = 3 * time.Second

	// maxTokenLength 是 Turnstile token 的長度上限（bytes）。
	maxTokenLength = 2048

	// maxResponseBytes 是回應最多讀多少，正常只有幾百 bytes。
	maxResponseBytes = 64 << 10
)

// 這些 error code 代表「token 本身不能用」；其他 code 是我們這邊或 Cloudflare 的問題
var rejectedTokenCodes = []string{"timeout-or-duplicate", "invalid-input-response"}

// Client 向 Turnstile 驗證 token。
type Client struct {
	httpClient *http.Client
	verifyURL  string
	secretKey  string
	timeout    time.Duration // 做成欄位只是為了讓測試縮短
}

// NewClient 建立 Client。
// httpClient 用來送 request；verifyURL 是 siteverify 位址，正式環境傳 DefaultVerifyURL；secretKey 是 Turnstile 的 secret key。
func NewClient(httpClient *http.Client, verifyURL, secretKey string) *Client {
	return &Client{httpClient: httpClient, verifyURL: verifyURL, secretKey: secretKey, timeout: verifyTimeout}
}

type verifyResponse struct {
	Success    bool     `json:"success"`
	ErrorCodes []string `json:"error-codes"`
}

// Verify 驗證 token（一個 token 只能驗成功一次）。
// ctx 是呼叫端的 context；token 是 client 送來的 captcha token。
// true 代表通過；false 加 nil 代表 token 不能用；回 error 代表驗證沒有完成。
// error 不含 secret key 和 token。
func (c *Client) Verify(ctx context.Context, token string) (bool, error) {
	if token == "" || len(token) > maxTokenLength {
		return false, nil
	}

	// 期限包含讀 body
	ctx, cancel := context.WithTimeout(ctx, c.timeout)
	defer cancel()

	// secret 和 token 只放 body，不放 URL：URL 會出現在 error 和 log
	form := url.Values{"secret": {c.secretKey}, "response": {token}}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.verifyURL, strings.NewReader(form.Encode()))
	if err != nil {
		return false, fmt.Errorf("build turnstile request: %w", err)
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return false, fmt.Errorf("call turnstile: %w", err)
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes))
	if err != nil {
		return false, fmt.Errorf("read turnstile response: %w", err)
	}

	// 不先看 status：失敗時的 status 沒有確認過，以 body 為準
	var result verifyResponse
	if err := json.Unmarshal(body, &result); err != nil {
		return false, fmt.Errorf("decode turnstile response: status %d", resp.StatusCode)
	}
	if result.Success {
		return true, nil
	}

	isOtherFailure := func(code string) bool { return !slices.Contains(rejectedTokenCodes, code) }
	// 沒有任何 code 也當成失敗原因不明
	if len(result.ErrorCodes) == 0 || slices.ContainsFunc(result.ErrorCodes, isOtherFailure) {
		return false, fmt.Errorf("turnstile verify failed: status %d, error codes %q", resp.StatusCode, result.ErrorCodes)
	}
	return false, nil
}
