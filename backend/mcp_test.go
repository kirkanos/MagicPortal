package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// headerTransport adds the password to every request of the MCP client.
type headerTransport struct{ pw string }

func (h headerTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	r = r.Clone(r.Context())
	if h.pw != "" {
		r.Header.Set("X-Upload-Password", h.pw)
	}
	return http.DefaultTransport.RoundTrip(r)
}

func mcpSession(t *testing.T, pw string) (*mcp.ClientSession, error) {
	t.Helper()
	srv := httptest.NewServer(newMux())
	t.Cleanup(srv.Close)
	c := mcp.NewClient(&mcp.Implementation{Name: "test", Version: "1"}, nil)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	t.Cleanup(cancel)
	cs, err := c.Connect(ctx, &mcp.StreamableClientTransport{
		Endpoint:   srv.URL + "/api/mcp",
		HTTPClient: &http.Client{Transport: headerTransport{pw}},
		MaxRetries: -1,
	}, nil)
	if err == nil {
		t.Cleanup(func() { cs.Close() })
	}
	return cs, err
}

func callTool(t *testing.T, cs *mcp.ClientSession, name string, args any) *mcp.CallToolResult {
	t.Helper()
	res, err := cs.CallTool(context.Background(), &mcp.CallToolParams{Name: name, Arguments: args})
	if err != nil {
		t.Fatalf("%s: %v", name, err)
	}
	return res
}

func resultText(res *mcp.CallToolResult) string {
	for _, c := range res.Content {
		if tc, ok := c.(*mcp.TextContent); ok {
			return tc.Text
		}
	}
	return ""
}

func TestMCPNeedsThePassword(t *testing.T) {
	newDebugTest(t)
	withPassword(t, "secret")
	if _, err := mcpSession(t, ""); err == nil {
		t.Fatal("connected without password")
	}
	if _, err := mcpSession(t, "wrong"); err == nil {
		t.Fatal("connected with a wrong password")
	}
}

func TestMCPShowsDebugReportsWithTheirPicture(t *testing.T) {
	newDebugTest(t)
	withPassword(t, "secret")
	id, _, _ := storeDebugEvent(debugEventIn{UID: "u", Kind: "scan", Session: "s",
		Data: json.RawMessage(`{"outcome":"unmatched","reading":{"name":"Jace"}}`)}, testJPEG, time.Now())
	cs, err := mcpSession(t, "secret")
	if err != nil {
		t.Fatal(err)
	}
	list := callTool(t, cs, "debug_events_list", map[string]any{"text": "jace"})
	if !strings.Contains(resultText(list), `"outcome":"unmatched"`) {
		t.Errorf("list: %s", resultText(list))
	}
	got := callTool(t, cs, "debug_event_get", map[string]any{"id": id})
	var img *mcp.ImageContent
	for _, c := range got.Content {
		if ic, ok := c.(*mcp.ImageContent); ok {
			img = ic
		}
	}
	if img == nil || img.MIMEType != "image/jpeg" || string(img.Data) != string(testJPEG) {
		t.Errorf("image: %+v", got.Content)
	}
	if res := callTool(t, cs, "debug_event_get", map[string]any{"id": 999}); !res.IsError {
		t.Error("unknown id is no error")
	}
}

func TestMCPWritesGoThroughTheAPI(t *testing.T) {
	newDebugTest(t)
	seedWriteCatalog(t)
	withPassword(t, "secret")
	cs, err := mcpSession(t, "secret")
	if err != nil {
		t.Fatal(err)
	}
	add := callTool(t, cs, "collection_add", map[string]any{"items": []map[string]any{
		{"setCode": "SNC", "collectorNumber": "47", "binderName": "Kiste"},
	}})
	if add.IsError {
		t.Fatalf("add: %s", resultText(add))
	}
	var qty int
	_ = db.QueryRow(`SELECT quantity FROM collection WHERE set_code = 'snc' AND collector_number = '47' AND binder_name = 'Kiste'`).Scan(&qty)
	if qty != 1 {
		t.Fatalf("quantity %d", qty)
	}
	var id int64
	_ = db.QueryRow(`SELECT id FROM collection WHERE binder_name = 'Kiste'`).Scan(&id)
	upd := callTool(t, cs, "collection_update", map[string]any{"id": id, "quantity": 3, "language": "de"})
	if upd.IsError || !strings.Contains(resultText(upd), `"language":"de"`) {
		t.Fatalf("update: %s", resultText(upd))
	}
	// The API's validation answers, not a second copy of it.
	bad := callTool(t, cs, "collection_add", map[string]any{"items": []map[string]any{{"setCode": "xxx", "collectorNumber": "1"}}})
	if !bad.IsError || !strings.Contains(resultText(bad), "HTTP 4") {
		t.Errorf("unknown card: %s", resultText(bad))
	}
	found := callTool(t, cs, "collection_search", map[string]any{"binder": "Kiste"})
	if !strings.Contains(resultText(found), `"total":1`) {
		t.Errorf("search: %s", resultText(found))
	}
}
