package hibp

import (
	"errors"
	"io"
	"strings"
	"testing"
	"testing/iotest"
)

func TestSplitHash(t *testing.T) {
	cases := []struct {
		name       string
		password   string
		wantPrefix string
		wantSuffix string
	}{
		{"common password", "password", "5BAA6", "1E4C9B93F3F0682250B6CF8331B7EE68FD8"},
		{"symbols and digits", "P@ssw0rd2024", "E894A", "F95A62706343219B0523BF64173726757D8"},
		// SHA-1 以 0 開頭：前導 0 不能掉
		{"hash starts with zero", "sample-pass-14", "0ACFC", "FAC747BDE0CEDACFB94A1FEB309F2BEB9A6"},
		{"non-ASCII", "密碼密碼密碼", "58979", "9D320F4312728EBF1F8F886A1AE12A26760"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given tc.password
			// When
			prefix, suffix := splitHash(tc.password)

			// Then
			if prefix != tc.wantPrefix || suffix != tc.wantSuffix {
				t.Errorf("splitHash(%q) = (%q, %q), want (%q, %q)", tc.password, prefix, suffix, tc.wantPrefix, tc.wantSuffix)
			}
		})
	}
}

func TestRangeContains(t *testing.T) {
	const (
		wanted = "1E4C9B93F3F0682250B6CF8331B7EE68FD8"
		other1 = "0018A45C4D1DEF81644B54AB7F969B88D65"
		other2 = "00D4F6E8FA6EECAD2A3AA415EEC418D38EC"
	)
	cases := []struct {
		name    string
		body    string
		want    bool
		wantErr bool
	}{
		{"first line", wanted + ":10\r\n" + other1 + ":1\r\n" + other2 + ":2\r\n", true, false},
		{"middle line", other1 + ":1\r\n" + wanted + ":10\r\n" + other2 + ":2\r\n", true, false},
		{"last line without newline", other1 + ":1\r\n" + other2 + ":2\r\n" + wanted + ":10", true, false},
		{"not found", other1 + ":1\r\n" + other2 + ":2\r\n", false, false},
		{"empty body", "", false, true},
		// proxy 的錯誤頁也可能有冒號
		{"html error page", "<html>\r\n<body style=\"color: red\">\r\nhttp://proxy.example/blocked\r\n</body>\r\n</html>\r\n", false, true},
		{"line suffix is longer", other1 + ":1\r\n" + wanted + "A:10\r\n", false, false},
		{"line suffix has extra leading char", other1 + ":1\r\nA" + wanted + ":10\r\n", false, false},
		{"line suffix is shorter", other1 + ":1\r\n" + wanted[:len(wanted)-1] + ":10\r\n", false, false},
		{"only in count part", other1 + ":" + wanted + "\r\n", false, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// Given
			body := strings.NewReader(tc.body)

			// When
			got, err := rangeContains(body, wanted)

			// Then
			if got != tc.want || (err != nil) != tc.wantErr {
				t.Errorf("rangeContains(%q, %q) = (%v, %v), want (%v, error: %v)", tc.body, wanted, got, err, tc.want, tc.wantErr)
			}
			// error 會進 log，不能帶回應內容
			if err != nil && (strings.Contains(err.Error(), "<") || strings.Contains(err.Error(), "proxy.example")) {
				t.Errorf("error: got %q, want it not to contain the body", err)
			}
		})
	}
}

func TestRangeContainsReadError(t *testing.T) {
	// Given：先讀得到幾行不相符的資料，接著斷線
	const wanted = "1E4C9B93F3F0682250B6CF8331B7EE68FD8"
	lines := "0018A45C4D1DEF81644B54AB7F969B88D65:1\r\n00D4F6E8FA6EECAD2A3AA415EEC418D38EC:2\r\n"
	errBroken := errors.New("connection broken")
	body := io.MultiReader(strings.NewReader(lines), iotest.ErrReader(errBroken))

	// When
	got, err := rangeContains(body, wanted)

	// Then
	if got || !errors.Is(err, errBroken) {
		t.Errorf("rangeContains(%q then read error, %q) = (%v, %v), want (false, error wrapping %v)", lines, wanted, got, err, errBroken)
	}
}
