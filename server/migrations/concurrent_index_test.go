package migrations

import (
	"errors"
	"io/fs"
	"strings"
	"testing"
)

// checkConcurrentIndex 檢查單一 migration 檔：同時有 CONCURRENTLY 和 IF NOT EXISTS 就回 error，其餘回 nil；sql 是整個檔案的內容。
func checkConcurrentIndex(sql string) error {
	// 不剝註解是刻意的：註解裡同時出現兩個字會誤報，但誤報是大聲失敗，不值得多寫。
	upper := strings.ToUpper(sql)
	// 只查 IF NOT EXISTS：一份多句的 CONCURRENTLY 在整合 test 跑 migration 時就會 25001，IF NOT EXISTS 只會在 prod 重跑時默默留下 INVALID index。
	if strings.Contains(upper, "CONCURRENTLY") && strings.Contains(upper, "IF NOT EXISTS") {
		return errors.New("CONCURRENTLY migration must not use IF NOT EXISTS (it would skip an INVALID index left by a failed build)")
	}
	return nil
}

// 這張表測檢查函式本身：目前沒有任何真實 migration 含 CONCURRENTLY，掃 FS 的 test 抓不到檢查函式寫錯.
func TestCheckConcurrentIndex(t *testing.T) {
	tests := []struct {
		name    string
		sql     string
		wantErr bool
	}{
		{"plain index if not exists", "CREATE INDEX IF NOT EXISTS a ON t(x);", false},
		{"single concurrent", "CREATE INDEX CONCURRENTLY a ON t(x);", false},
		{"concurrent drop with if exists", "DROP INDEX CONCURRENTLY IF EXISTS a;", false},
		{"concurrent if not exists", "CREATE INDEX CONCURRENTLY IF NOT EXISTS a ON t(x);", true},
		{"concurrent if not exists lowercase", "create index concurrently if not exists a on t(x);", true},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			err := checkConcurrentIndex(tc.sql)
			if (err != nil) != tc.wantErr {
				t.Errorf("checkConcurrentIndex(%q) error = %v, wantErr %v", tc.sql, err, tc.wantErr)
			}
		})
	}
}

// TestMigrationsConcurrentIndex 掃過所有嵌入的 migration 檔，逐一用 checkConcurrentIndex 檢查。
func TestMigrationsConcurrentIndex(t *testing.T) {
	names, err := fs.Glob(FS, "*.sql")
	if err != nil {
		t.Fatal(err)
	}
	// Glob 的 pattern 打錯（例如 "*.sq"）時 names 是空的，沒有這行 test 會空轉通過.
	if len(names) == 0 {
		t.Fatal("no migration files found")
	}
	for _, name := range names {
		b, err := fs.ReadFile(FS, name)
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		// 用 Errorf 不用 Fatalf：一個檔壞了仍繼續檢查，一次列出所有壞檔。
		if err := checkConcurrentIndex(string(b)); err != nil {
			t.Errorf("%s: %v", name, err)
		}
	}
}
