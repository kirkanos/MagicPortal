package main

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"mime/multipart"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// Debug reports from the Android app. With the debug mode switched on in the
// app, every scan is reported - what the camera read, what the matcher made of
// it, a crop of the card - and so is every correction the user makes
// afterwards (another printing, a removed line, a manual search). Crashes are
// always reported. This is what tells why a card is not recognised without
// sitting next to the phone; the MCP endpoint (mcp.go) makes it readable for
// an assistant, the REST endpoints for anything else.
//
// The events stay 30 days, at most debugMaxEvents of them. Image crops are
// JPEG files in debug/ next to the database, named by event id. None of it is
// part of the backup.

const (
	debugKeep       = 30 * 24 * time.Hour
	debugMaxEvents  = 10000
	debugMaxEvent   = 256 << 10
	debugMaxImage   = 2 << 20
	debugListLimit  = 50
	debugListMaxLim = 500
)

var debugKinds = map[string]bool{"scan": true, "correction": true, "crash": true}

// debugDirOverride lets tests keep the image files in a temp dir.
var debugDirOverride string

func debugDir() string {
	if debugDirOverride != "" {
		return debugDirOverride
	}
	return filepath.Join(backupTempDir(), "debug")
}

func debugImagePath(id int64) string {
	return filepath.Join(debugDir(), strconv.FormatInt(id, 10)+".jpg")
}

// debugEventIn is the "event" part the app sends.
type debugEventIn struct {
	UID     string          `json:"uid"`
	Kind    string          `json:"kind"`
	At      int64           `json:"at"` // epoch millis on the phone
	Device  string          `json:"device"`
	App     string          `json:"app"`
	Session string          `json:"session"`
	Data    json.RawMessage `json:"data"`
}

type debugEvent struct {
	ID         int64           `json:"id"`
	UID        string          `json:"uid"`
	Kind       string          `json:"kind"`
	At         string          `json:"at"`
	ReceivedAt string          `json:"receivedAt"`
	Device     string          `json:"device,omitempty"`
	App        string          `json:"app,omitempty"`
	Session    string          `json:"session,omitempty"`
	Data       json.RawMessage `json:"data,omitempty"`
	HasImage   bool            `json:"hasImage"`
}

var errDebugBad = errors.New("bad debug event")

func (in *debugEventIn) validate() error {
	in.Kind = strings.TrimSpace(in.Kind)
	switch {
	case in.UID == "" || len(in.UID) > 64:
		return fmt.Errorf("%w: uid missing or too long", errDebugBad)
	case !debugKinds[in.Kind]:
		return fmt.Errorf("%w: unknown kind %q", errDebugBad, in.Kind)
	case len(in.Device) > 200 || len(in.App) > 100 || len(in.Session) > 64:
		return fmt.Errorf("%w: device, app or session too long", errDebugBad)
	}
	if len(in.Data) == 0 {
		in.Data = json.RawMessage(`{}`)
	}
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(in.Data, &obj); err != nil {
		return fmt.Errorf("%w: data must be a JSON object", errDebugBad)
	}
	return nil
}

func isJPEG(b []byte) bool {
	return len(b) > 3 && b[0] == 0xFF && b[1] == 0xD8 && b[2] == 0xFF
}

// storeDebugEvent saves one event and its image. A uid seen before returns
// the stored event's id with dup set: the app retries after a lost answer.
func storeDebugEvent(in debugEventIn, img []byte, now time.Time) (id int64, dup bool, err error) {
	if err := in.validate(); err != nil {
		return 0, false, err
	}
	if img != nil && !isJPEG(img) {
		return 0, false, fmt.Errorf("%w: image is not a JPEG", errDebugBad)
	}
	if err := db.QueryRow(`SELECT id FROM debug_events WHERE uid = ?`, in.UID).Scan(&id); err == nil {
		return id, true, nil
	}
	at := now
	if in.At > 0 {
		at = time.UnixMilli(in.At)
	}
	res, err := db.Exec(`INSERT INTO debug_events(uid, kind, at, received_at, device, app, session, data, has_image)
		VALUES(?, ?, ?, ?, ?, ?, ?, ?, 0)`,
		in.UID, in.Kind, at.UTC().Format(time.RFC3339Nano), now.UTC().Format(time.RFC3339Nano),
		in.Device, in.App, in.Session, string(in.Data))
	if err != nil {
		return 0, false, err
	}
	id, _ = res.LastInsertId()
	if img != nil {
		if err := os.MkdirAll(debugDir(), 0o755); err == nil {
			if err := os.WriteFile(debugImagePath(id), img, 0o644); err == nil {
				_, _ = db.Exec(`UPDATE debug_events SET has_image = 1 WHERE id = ?`, id)
			} else {
				log.Printf("[debug] image of event %d: %v", id, err)
			}
		}
	}
	if in.Kind == "crash" {
		var c struct {
			Message string `json:"message"`
		}
		_ = json.Unmarshal(in.Data, &c)
		msg, _, _ := strings.Cut(c.Message, "\n")
		if len(msg) > 200 {
			msg = msg[:200]
		}
		logActivity("error", "App", fmt.Sprintf("App crash reported (%s, %s): %s", in.Device, in.App, msg))
	}
	return id, false, nil
}

// debugFilter selects events for the list; zero values mean "any".
type debugFilter struct {
	Kind     string
	Session  string
	Text     string // substring of the data JSON (a card name, a set code)
	BeforeID int64  // paging: events older than this id
	Since    time.Time
	Limit    int
}

// listDebugEvents returns events newest first. withData false leaves out the
// data JSON, for an overview.
func listDebugEvents(f debugFilter, withData bool) ([]debugEvent, error) {
	where := []string{"1 = 1"}
	var args []any
	if f.Kind != "" {
		where = append(where, "kind = ?")
		args = append(args, f.Kind)
	}
	if f.Session != "" {
		where = append(where, "session = ?")
		args = append(args, f.Session)
	}
	if f.Text != "" {
		where = append(where, "instr(lower(data), lower(?)) > 0")
		args = append(args, f.Text)
	}
	if f.BeforeID > 0 {
		where = append(where, "id < ?")
		args = append(args, f.BeforeID)
	}
	if !f.Since.IsZero() {
		where = append(where, "received_at >= ?")
		args = append(args, f.Since.UTC().Format(time.RFC3339Nano))
	}
	limit := f.Limit
	if limit <= 0 {
		limit = debugListLimit
	}
	if limit > debugListMaxLim {
		limit = debugListMaxLim
	}
	data := "''"
	if withData {
		data = "data"
	}
	rows, err := db.Query(`SELECT id, uid, kind, at, received_at, device, app, session, `+data+`, has_image
		FROM debug_events WHERE `+strings.Join(where, " AND ")+` ORDER BY id DESC LIMIT ?`, append(args, limit)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []debugEvent{}
	for rows.Next() {
		e, err := scanDebugEvent(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	return out, rows.Err()
}

func getDebugEvent(id int64) (debugEvent, error) {
	return scanDebugEvent(db.QueryRow(`SELECT id, uid, kind, at, received_at, device, app, session, data, has_image
		FROM debug_events WHERE id = ?`, id))
}

func scanDebugEvent(s interface{ Scan(...any) error }) (debugEvent, error) {
	var e debugEvent
	var device, app, session, data sql.NullString
	var img int
	if err := s.Scan(&e.ID, &e.UID, &e.Kind, &e.At, &e.ReceivedAt, &device, &app, &session, &data, &img); err != nil {
		return e, err
	}
	e.Device, e.App, e.Session, e.HasImage = device.String, app.String, session.String, img == 1
	if data.String != "" {
		e.Data = json.RawMessage(data.String)
	}
	return e, nil
}

// pruneDebugEvents drops events older than debugKeep and beyond
// debugMaxEvents, with their images.
func pruneDebugEvents(now time.Time) int {
	rows, err := db.Query(`SELECT id, has_image FROM debug_events
		WHERE received_at < ? OR id NOT IN (SELECT id FROM debug_events ORDER BY id DESC LIMIT ?)`,
		now.Add(-debugKeep).UTC().Format(time.RFC3339Nano), debugMaxEvents)
	if err != nil {
		return 0
	}
	var ids []int64
	var imgs []int64
	for rows.Next() {
		var id int64
		var img int
		if rows.Scan(&id, &img) == nil {
			ids = append(ids, id)
			if img == 1 {
				imgs = append(imgs, id)
			}
		}
	}
	rows.Close()
	for _, id := range ids {
		_, _ = db.Exec(`DELETE FROM debug_events WHERE id = ?`, id)
	}
	for _, id := range imgs {
		_ = os.Remove(debugImagePath(id))
	}
	return len(ids)
}

func startDebugScheduler() {
	go func() {
		for {
			if n := pruneDebugEvents(time.Now()); n > 0 {
				log.Printf("[debug] %d old debug events removed", n)
			}
			time.Sleep(time.Hour)
		}
	}()
}

// ---- HTTP ----

// POST /api/debug/events, multipart: "event" (JSON) and optionally "image"
// (JPEG). 201 for a new event, 200 with duplicate for a retried one.
func handleDebugEventPost(w http.ResponseWriter, r *http.Request) {
	if !authorized(r) {
		http.Error(w, "Wrong or missing password", 403)
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, debugMaxEvent+debugMaxImage+64<<10)
	mr, err := r.MultipartReader()
	if err != nil {
		http.Error(w, "multipart/form-data expected", 400)
		return
	}
	var event, img []byte
	for {
		part, err := mr.NextPart()
		if err == io.EOF {
			break
		}
		if err != nil {
			debugReadError(w, err)
			return
		}
		switch part.FormName() {
		case "event":
			event, err = readPart(part, debugMaxEvent)
		case "image":
			img, err = readPart(part, debugMaxImage)
		}
		part.Close()
		if err != nil {
			debugReadError(w, err)
			return
		}
	}
	if event == nil {
		http.Error(w, "part \"event\" missing", 400)
		return
	}
	var in debugEventIn
	if err := json.Unmarshal(event, &in); err != nil {
		http.Error(w, "invalid event JSON: "+err.Error(), 400)
		return
	}
	id, dup, err := storeDebugEvent(in, img, time.Now())
	switch {
	case errors.Is(err, errDebugBad):
		http.Error(w, err.Error(), 400)
		return
	case err != nil:
		http.Error(w, "could not store the event", 500)
		return
	}
	if dup {
		writeJSON(w, map[string]any{"id": id, "duplicate": true})
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(http.StatusCreated)
	_ = json.NewEncoder(w).Encode(map[string]any{"id": id})
}

var errPartTooLarge = errors.New("part too large")

func readPart(p *multipart.Part, max int64) ([]byte, error) {
	b, err := io.ReadAll(io.LimitReader(p, max+1))
	if err != nil {
		return nil, err
	}
	if int64(len(b)) > max {
		return nil, errPartTooLarge
	}
	return b, nil
}

func debugReadError(w http.ResponseWriter, err error) {
	var mbe *http.MaxBytesError
	if errors.Is(err, errPartTooLarge) || errors.As(err, &mbe) {
		http.Error(w, "event or image too large", http.StatusRequestEntityTooLarge)
		return
	}
	http.Error(w, "could not read the upload: "+err.Error(), 400)
}

// GET /api/debug/events?kind=&session=&q=&before=&limit=&data=1
func handleDebugEventList(w http.ResponseWriter, r *http.Request) {
	if !authorized(r) {
		http.Error(w, "Wrong or missing password", 403)
		return
	}
	q := r.URL.Query()
	f := debugFilter{Kind: q.Get("kind"), Session: q.Get("session"), Text: q.Get("q")}
	f.BeforeID, _ = strconv.ParseInt(q.Get("before"), 10, 64)
	f.Limit, _ = strconv.Atoi(q.Get("limit"))
	events, err := listDebugEvents(f, q.Get("data") == "1")
	if err != nil {
		http.Error(w, "query failed", 500)
		return
	}
	writeJSON(w, events)
}

// GET /api/debug/events/{id}
func handleDebugEventGet(w http.ResponseWriter, r *http.Request) {
	if !authorized(r) {
		http.Error(w, "Wrong or missing password", 403)
		return
	}
	id, _ := strconv.ParseInt(r.PathValue("id"), 10, 64)
	e, err := getDebugEvent(id)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	writeJSON(w, e)
}

// GET /api/debug/events/{id}/image
func handleDebugEventImage(w http.ResponseWriter, r *http.Request) {
	if !authorized(r) {
		http.Error(w, "Wrong or missing password", 403)
		return
	}
	id, _ := strconv.ParseInt(r.PathValue("id"), 10, 64)
	b, err := os.ReadFile(debugImagePath(id))
	if err != nil {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "private, max-age=86400")
	_, _ = io.Copy(w, bytes.NewReader(b))
}
