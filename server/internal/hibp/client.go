package hibp

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"time"
)

const (
	// DefaultBaseURL 是正式的 HIBP range API 位址。
	DefaultBaseURL = "https://api.pwnedpasswords.com"

	// lookupTimeout 是一次查詢最多花的時間。
	lookupTimeout = time.Second
)

// Client 向 HIBP 查詢密碼是否外洩。
type Client struct {
	httpClient *http.Client
	baseURL    string
	timeout    time.Duration // 做成欄位只是為了讓測試縮短
}

// NewClient 建立 Client。
// httpClient 用來送 request；baseURL 是 API 位址（結尾不含 /），正式環境傳 DefaultBaseURL。
func NewClient(httpClient *http.Client, baseURL string) *Client {
	return &Client{httpClient: httpClient, baseURL: baseURL, timeout: lookupTimeout}
}

// withoutURL 拿掉 error 裡的 URL。
// http.Client 的 error 帶完整 URL，裡面有 hash prefix，不能讓它進 log。
func withoutURL(err error) error {
	var urlErr *url.Error
	if errors.As(err, &urlErr) {
		return urlErr.Err
	}
	return err
}

// IsBreached 查詢密碼是否出現在 HIBP 的外洩資料。
// ctx 是呼叫端的 context；password 是明文密碼。
// breached 為 true 代表密碼外洩過。回傳 false 加 error 代表查詢沒有完成，要怎麼處理由呼叫端決定。
func (c *Client) IsBreached(ctx context.Context, password string) (bool, error) {
	prefix, suffix := splitHash(password)
	// 只送 prefix，HIBP 不會知道完整的 hash
	rangeURL := c.baseURL + "/range/" + prefix

	// 期限包含讀 body：內容傳到一半卡住也會中斷
	ctx, cancel := context.WithTimeout(ctx, c.timeout)
	defer cancel()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, rangeURL, nil)
	if err != nil {
		return false, fmt.Errorf("build hibp request: %w", withoutURL(err))
	}

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return false, fmt.Errorf("call hibp: %w", withoutURL(err))
	}
	defer resp.Body.Close()

	// HIBP 回 4xx / 5xx 時 Do 不會回 error；不檢查的話，錯誤頁會被當成「沒外洩」
	if resp.StatusCode != http.StatusOK {
		return false, fmt.Errorf("call hibp: status %d", resp.StatusCode)
	}

	return rangeContains(resp.Body, suffix)
}
