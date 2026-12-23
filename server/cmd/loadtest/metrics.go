package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// 從 server 自己的 /metrics（Prometheus 文字格式，內部 port、唯讀的 GET；URL 來自 -metrics-servers）讀 POST /rooms/{public_id}/messages 的
// http_request_duration_seconds sum / count，量測窗口起點與終點各讀一次，相減得到 handler 的平均耗時。
// 這是 middleware 看到的整個 handler（含 auth、限流、DB、PUBLISH），拿來和 DB / limiter / publish 的分項相減，就看得到沒被分項解釋的時間。
// 限制：histogram 不分 status（201 / 429 / 4xx 都混在一起）；起點與終點各有幾 ms 的讀取時間、窗口邊界上還在處理的請求會被算進或漏掉，所以是近似值。

const (
	postDurationMetric = "http_request_duration_seconds"
	postRouteLabel     = `path="/rooms/{public_id}/messages"`
	postMethodLabel    = `method="POST"`
)

type durationSnapshot struct {
	SumSeconds float64
	Count      int64
}

// 從 /metrics 的文字內容挑出 POST messages 那一組的 _sum 與 _count；找不到 = ok false（還沒有人打過這條 route 時就是這樣）
func parsePostDuration(r io.Reader) (snap durationSnapshot, ok bool, err error) {
	sc := bufio.NewScanner(r)
	sc.Buffer(make([]byte, 0, 64*1024), 1<<20)
	for sc.Scan() {
		line := sc.Text()
		var isSum bool
		switch {
		case strings.HasPrefix(line, postDurationMetric+"_sum{"):
			isSum = true
		case strings.HasPrefix(line, postDurationMetric+"_count{"):
		default:
			continue
		}
		if !strings.Contains(line, postMethodLabel) || !strings.Contains(line, postRouteLabel) {
			continue
		}
		i := strings.LastIndexByte(line, ' ')
		if i < 0 {
			return snap, false, fmt.Errorf("unexpected metrics line %q", line)
		}
		v, perr := strconv.ParseFloat(line[i+1:], 64)
		if perr != nil {
			return snap, false, fmt.Errorf("unexpected metrics line %q", line)
		}
		if isSum {
			snap.SumSeconds = v
		} else {
			snap.Count = int64(v)
		}
		ok = true
	}
	return snap, ok, sc.Err()
}

// server 的 /metrics 不在 API port 上，要另外的 URL
const defaultMetricsPort = "9091"

// 回傳跟 servers 同順序、同長度的 metrics base URL。explicit 空的就把每個 server URL 的 port 換成 9091
// 一樣走 checkServerURLs：這些 URL 也會被連線，不能繞過「只打本機」的限制
func resolveMetricsURLs(servers []string, explicit string, inCompose bool) ([]string, error) {
	raws := splitList(explicit)
	if len(raws) == 0 {
		for _, s := range servers {
			u, err := url.Parse(s)
			if err != nil {
				return nil, errors.New("server URL is not a valid URL")
			}
			u.Host = net.JoinHostPort(u.Hostname(), defaultMetricsPort)
			raws = append(raws, u.String())
		}
	}
	if len(raws) != len(servers) {
		return nil, fmt.Errorf("got %d URLs for %d -servers: need one per server, in the same order", len(raws), len(servers))
	}
	bases, err := checkServerURLs(raws, inCompose)
	if err != nil {
		return nil, err
	}
	// 兩台 server 在同一台機器上時，推導出來的 metrics URL 會一樣；不擋的話同一份 /metrics 會被讀兩次，報告還會算在兩台名下
	seen := map[string]bool{}
	for _, b := range bases {
		if seen[b] {
			return nil, fmt.Errorf("%s is used for more than one server; pass one URL per server", b)
		}
		seen[b] = true
	}
	return bases, nil
}

// GET base/metrics 一次，body 交給 parse；non-200 或 timeout 回 error。stuck 情境（stuck.go）也用這個
func fetchMetrics(ctx context.Context, client *http.Client, base string, parse func(io.Reader) error) error {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, base+"/metrics", nil)
	if err != nil {
		return err
	}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		io.Copy(io.Discard, resp.Body)
		return fmt.Errorf("GET /metrics returned %d", resp.StatusCode)
	}
	return parse(resp.Body)
}

// GET base/metrics 一次，取 POST messages 的 duration 快照
func fetchPostDuration(ctx context.Context, client *http.Client, base string) (durationSnapshot, error) {
	var snap durationSnapshot
	err := fetchMetrics(ctx, client, base, func(r io.Reader) (perr error) {
		snap, _, perr = parsePostDuration(r) // 找不到 = 還沒有 POST，視為 0
		return perr
	})
	if err != nil {
		return durationSnapshot{}, err
	}
	return snap, nil
}

type handlerTiming struct {
	Server string  `json:"server"`
	Count  int64   `json:"count"`
	MeanMs float64 `json:"mean_ms"`
	Note   string  `json:"note,omitempty"`
}

// 窗口內 POST handler 的耗時：每台 server 一筆，加上合併（以筆數加權）的平均
type handlerSummary struct {
	Servers []handlerTiming `json:"servers,omitempty"`
	Count   int64           `json:"count"`
	MeanMs  float64         `json:"mean_ms"`
}

// 起點 / 終點的快照相減。任何一邊缺（讀取失敗）就在該 server 的 Note 寫原因，不算進合併平均
func summarizeHandler(servers []string, before, after map[string]durationSnapshot, errs map[string]error) handlerSummary {
	var out handlerSummary
	var sumSec float64
	for _, base := range servers {
		h := handlerTiming{Server: base}
		b, okB := before[base]
		a, okA := after[base]
		switch {
		case errs[base] != nil:
			h.Note = "cannot read /metrics: " + errs[base].Error()
		case !okB || !okA:
			h.Note = "missing a /metrics snapshot"
		case a.Count < b.Count || a.SumSeconds < b.SumSeconds:
			h.Note = "counters went backwards (server restarted?)"
		default:
			h.Count = a.Count - b.Count
			if h.Count > 0 {
				h.MeanMs = (a.SumSeconds - b.SumSeconds) / float64(h.Count) * 1000
			}
			out.Count += h.Count
			sumSec += a.SumSeconds - b.SumSeconds
		}
		out.Servers = append(out.Servers, h)
	}
	if out.Count > 0 {
		out.MeanMs = sumSec / float64(out.Count) * 1000
	}
	return out
}

// 對每台 server 各讀一次：從 metricsServers[i] 讀，結果記在 servers[i] 名下（報告一律用 -servers 的 URL）
func snapshotAllHandlers(ctx context.Context, client *http.Client, servers, metricsServers []string) (map[string]durationSnapshot, map[string]error) {
	snaps := map[string]durationSnapshot{}
	errs := map[string]error{}
	for i, base := range servers {
		s, err := fetchPostDuration(ctx, client, metricsServers[i])
		if err != nil {
			errs[base] = err
			continue
		}
		snaps[base] = s
	}
	return snaps, errs
}
