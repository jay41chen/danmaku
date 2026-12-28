// 查詢密碼是否出現在 Have I Been Pwned 的外洩資料，只送 SHA-1 前 5 碼
package hibp

import (
	"bufio"
	"crypto/sha1"
	"fmt"
	"io"
	"strings"
)

const (
	prefixLength = 5
)

// splitHash 算出密碼的 SHA-1（40 個大寫 hex 字元）並切成兩段。
// password 是明文密碼；prefix 是前 5 個字元，suffix 是剩下的 35 個字元。
func splitHash(password string) (prefix, suffix string) {
	// SHA-1 只是 HIBP API 規定的查詢編號，儲存密碼用的是 bcrypt
	shaBytes := sha1.Sum([]byte(password))
	// 用大寫 hex：HIBP 回傳的是大寫
	upperSha := fmt.Sprintf("%X", shaBytes)
	return upperSha[:prefixLength], upperSha[prefixLength:]
}

// rangeContains 回報 HIBP 的回應裡有沒有指定的 suffix。
// body 是回應內容，每行一筆 SUFFIX:COUNT，以 \r\n 換行；suffix 是要找的 35 個字元。
// 某一行冒號前的部分等於 suffix 時回傳 true；讀取 body 失敗時回傳包裝過的 error。
func rangeContains(body io.Reader, suffix string) (bool, error) {
	scanner := bufio.NewScanner(body)
	for scanner.Scan() {
		line := scanner.Text()
		before, _, found := strings.Cut(line, ":")
		if !found {
			continue
		}
		// 冒號前整段比對，只是開頭或結尾相同不算
		if before == suffix {
			return true, nil
		}
	}
	// 迴圈後一定要檢查：正常讀完和讀到一半壞掉，Scan() 都回傳 false。
	// 把讀壞當成「沒找到」，外洩過的密碼會直接放行，而且沒有任何 log。
	if err := scanner.Err(); err != nil {
		return false, fmt.Errorf("read hibp response: %w", err)
	}
	return false, nil
}
