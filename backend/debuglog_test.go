package main

import (
	"bytes"
	"encoding/json"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

var testJPEG = []byte{0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, 'J', 'F', 'I', 'F'}

func newDebugTest(t *testing.T) {
	t.Helper()
	newTestDB(t)
	debugDirOverride = t.TempDir()
	t.Cleanup(func() { debugDirOverride = "" })
}

func debugUpload(t *testing.T, event string, img []byte) *httptest.ResponseRecorder {
	t.Helper()
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	if event != "" {
		_ = mw.WriteField("event", event)
	}
	if img != nil {
		fw, _ := mw.CreateFormFile("image", "card.jpg")
		_, _ = fw.Write(img)
	}
	_ = mw.Close()
	r := httptest.NewRequest("POST", "/api/debug/events", &body)
	r.Header.Set("Content-Type", mw.FormDataContentType())
	rec := httptest.NewRecorder()
	handleDebugEventPost(rec, r)
	return rec
}

func TestDebugEventIsStoredOnceWithItsImage(t *testing.T) {
	newDebugTest(t)
	ev := `{"uid":"u-1","kind":"scan","at":1765360000000,"device":"Pixel","app":"0.1.229","session":"s-1",
		"data":{"outcome":"unmatched","reading":{"name":"Jace","set":"fra"}}}`
	rec := debugUpload(t, ev, testJPEG)
	if rec.Code != 201 {
		t.Fatalf("first: %d %s", rec.Code, rec.Body)
	}
	var out struct {
		ID        int64 `json:"id"`
		Duplicate bool  `json:"duplicate"`
	}
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	// A retry after a lost answer: same id, nothing new.
	rec = debugUpload(t, ev, testJPEG)
	var again struct {
		ID        int64 `json:"id"`
		Duplicate bool  `json:"duplicate"`
	}
	_ = json.Unmarshal(rec.Body.Bytes(), &again)
	if rec.Code != 200 || !again.Duplicate || again.ID != out.ID {
		t.Fatalf("retry: %d %s", rec.Code, rec.Body)
	}

	e, err := getDebugEvent(out.ID)
	if err != nil || !e.HasImage || e.Session != "s-1" || !strings.Contains(string(e.Data), "Jace") {
		t.Fatalf("stored: %+v %v", e, err)
	}
	if !strings.HasPrefix(e.At, "2025-12-10T") {
		t.Errorf("at from the phone: %s", e.At)
	}
	if b, _ := os.ReadFile(debugImagePath(out.ID)); !bytes.Equal(b, testJPEG) {
		t.Error("image not stored")
	}
	list, _ := listDebugEvents(debugFilter{Text: "jace"}, false)
	if len(list) != 1 || list[0].Data != nil {
		t.Errorf("list: %+v", list)
	}
}

func TestDebugEventRejectsBadInput(t *testing.T) {
	newDebugTest(t)
	for name, c := range map[string]struct {
		event string
		img   []byte
		code  int
	}{
		"no event":       {"", nil, 400},
		"unknown kind":   {`{"uid":"a","kind":"party"}`, nil, 400},
		"no uid":         {`{"kind":"scan"}`, nil, 400},
		"data no object": {`{"uid":"a","kind":"scan","data":[1]}`, nil, 400},
		"not a jpeg":     {`{"uid":"a","kind":"scan"}`, []byte("GIF89a"), 400},
		"image too big":  {`{"uid":"a","kind":"scan"}`, append(append([]byte{}, testJPEG...), make([]byte, debugMaxImage)...), 413},
	} {
		if rec := debugUpload(t, c.event, c.img); rec.Code != c.code {
			t.Errorf("%s: %d %s", name, rec.Code, rec.Body)
		}
	}
}

func TestDebugEventsNeedThePassword(t *testing.T) {
	newDebugTest(t)
	withPassword(t, "secret")
	if rec := debugUpload(t, `{"uid":"a","kind":"scan"}`, nil); rec.Code != 403 {
		t.Errorf("upload without password: %d", rec.Code)
	}
	rec := httptest.NewRecorder()
	handleDebugEventList(rec, httptest.NewRequest("GET", "/api/debug/events", nil))
	if rec.Code != 403 {
		t.Errorf("list without password: %d", rec.Code)
	}
	r := httptest.NewRequest("GET", "/api/debug/events", nil)
	r.Header.Set("X-Upload-Password", "secret")
	rec = httptest.NewRecorder()
	handleDebugEventList(rec, r)
	if rec.Code != http.StatusOK {
		t.Errorf("list with password: %d", rec.Code)
	}
}

func TestCrashesShowInTheActivityLog(t *testing.T) {
	newDebugTest(t)
	in := debugEventIn{UID: "c-1", Kind: "crash", Device: "Pixel", App: "0.1.227",
		Data: json.RawMessage(`{"message":"java.lang.IllegalArgumentException: Key \"37848\" was already used.\n\tat ..."}`)}
	if _, _, err := storeDebugEvent(in, nil, time.Now()); err != nil {
		t.Fatal(err)
	}
	var msg string
	_ = db.QueryRow(`SELECT message FROM activity_log ORDER BY id DESC LIMIT 1`).Scan(&msg)
	if !strings.Contains(msg, "37848") || strings.Contains(msg, "\tat") {
		t.Errorf("activity: %q", msg)
	}
}

func TestOldDebugEventsArePruned(t *testing.T) {
	newDebugTest(t)
	now := time.Now()
	old, _, _ := storeDebugEvent(debugEventIn{UID: "old", Kind: "scan"}, testJPEG, now.Add(-31*24*time.Hour))
	fresh, _, _ := storeDebugEvent(debugEventIn{UID: "new", Kind: "scan"}, testJPEG, now)
	if n := pruneDebugEvents(now); n != 1 {
		t.Fatalf("pruned %d", n)
	}
	if _, err := os.Stat(debugImagePath(old)); !os.IsNotExist(err) {
		t.Error("old image kept")
	}
	if _, err := getDebugEvent(fresh); err != nil {
		t.Error("fresh event gone")
	}
}
