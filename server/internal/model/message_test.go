package model

import "testing"

func TestHistoryCursorHasCursor(t *testing.T) {
	tests := []struct {
		name   string
		cursor HistoryCursor
		want   bool
	}{
		{"zero value means no cursor", HistoryCursor{}, false},
		{"explicit newest has no cursor", HistoryCursor{Direction: HistoryNewest}, false},
		{"after with id has cursor", HistoryCursor{Direction: HistoryAfter, ID: 5}, true},
		{"before with id has cursor", HistoryCursor{Direction: HistoryBefore, ID: 5}, true},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := tt.cursor.HasCursor(); got != tt.want {
				t.Errorf("HasCursor() = %v, want %v", got, tt.want)
			}
		})
	}
}
