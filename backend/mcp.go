package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strconv"
	"strings"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// MCP endpoint (POST /api/mcp): the debug reports of the Android app and the
// collection, for an assistant such as Claude Code.
//
//	claude mcp add --transport http magic-portal https://mtg.example/api/mcp \
//	  --header "X-Upload-Password: ..."
//
// Same password as every write; without it nothing is answered, reads
// included - the debug reports hold camera pictures. Stateless and with plain
// JSON answers, so it passes nginx without streaming.
//
// The collection tools do not touch the database themselves: they call the
// REST handlers in-process, with the caller's password. Validation, merging,
// activity log and metrics are therefore exactly those of the app and the web
// interface.

func newMCPHandler(api http.Handler) http.Handler {
	server := mcp.NewServer(&mcp.Implementation{Name: "magic-portal", Version: "1"}, &mcp.ServerOptions{
		Instructions: "Magic: The Gathering collection (Magic Portal). Debug reports from the Android " +
			"scanner (debug_events_*), the collection and its binders, decks and wishlist. Cards are " +
			"identified by set code + collector number (Scryfall vocabulary, lowercase set code); " +
			"collection rows by their id. Writes change the real collection: say what you are going " +
			"to change before calling a write tool.",
	})
	addDebugTools(server)
	addCollectionTools(server, api)
	h := mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return server },
		&mcp.StreamableHTTPOptions{Stateless: true, JSONResponse: true})
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// No password configured counts as locked here even with
		// ALLOW_NO_PASSWORD: the reports carry pictures from the camera.
		if (uploadPassword == "" && os.Getenv("MCP_ALLOW_NO_PASSWORD") != "true") || !authorized(r) {
			http.Error(w, "Wrong or missing password (X-Upload-Password)", 403)
			return
		}
		h.ServeHTTP(w, r)
	})
}

func readOnly(title string) *mcp.ToolAnnotations {
	return &mcp.ToolAnnotations{Title: title, ReadOnlyHint: true, IdempotentHint: true}
}

func writing(title string, destructive bool) *mcp.ToolAnnotations {
	return &mcp.ToolAnnotations{Title: title, DestructiveHint: &destructive}
}

func textResult(v any) *mcp.CallToolResult {
	b, _ := json.Marshal(v)
	return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: string(b)}}}
}

func errResult(format string, a ...any) *mcp.CallToolResult {
	return &mcp.CallToolResult{IsError: true, Content: []mcp.Content{&mcp.TextContent{Text: fmt.Sprintf(format, a...)}}}
}

// ---- debug reports ----

type debugListIn struct {
	Kind     string `json:"kind,omitempty" jsonschema:"scan, correction or crash; empty = all"`
	Session  string `json:"session,omitempty" jsonschema:"only this scanner session (uuid from an event)"`
	Text     string `json:"text,omitempty" jsonschema:"substring of the event data, e.g. a card name or set code"`
	BeforeID int64  `json:"before_id,omitempty" jsonschema:"paging: only events older than this id"`
	Limit    int    `json:"limit,omitempty" jsonschema:"at most this many (default 20, max 100)"`
}

type debugGetIn struct {
	ID      int64 `json:"id" jsonschema:"event id"`
	NoImage bool  `json:"no_image,omitempty" jsonschema:"leave out the card picture"`
}

func addDebugTools(s *mcp.Server) {
	mcp.AddTool(s, &mcp.Tool{
		Name: "debug_events_list",
		Description: "Debug reports of the Android app, newest first. kind scan: one recognised card " +
			"(data.outcome accepted) or a card the scanner saw but could not match (data.outcome unmatched), " +
			"with the OCR reading, the matcher's result and alternatives. kind correction: the user changed " +
			"a result afterwards (data.action printing/remove/manual/language/foil) - the most telling ones. " +
			"kind crash: stack trace. hasImage says whether debug_event_get can show the card crop.",
		Annotations: readOnly("List debug reports"),
	}, func(ctx context.Context, req *mcp.CallToolRequest, in debugListIn) (*mcp.CallToolResult, any, error) {
		limit := in.Limit
		if limit <= 0 {
			limit = 20
		}
		if limit > 100 {
			limit = 100
		}
		events, err := listDebugEvents(debugFilter{Kind: in.Kind, Session: in.Session, Text: in.Text, BeforeID: in.BeforeID, Limit: limit}, true)
		if err != nil {
			return errResult("query failed: %v", err), nil, nil
		}
		return textResult(events), nil, nil
	})

	mcp.AddTool(s, &mcp.Tool{
		Name:        "debug_event_get",
		Description: "One debug report with all its data and, if there is one, the card crop the scanner worked on.",
		Annotations: readOnly("Show a debug report"),
	}, func(ctx context.Context, req *mcp.CallToolRequest, in debugGetIn) (*mcp.CallToolResult, any, error) {
		e, err := getDebugEvent(in.ID)
		if err != nil {
			return errResult("no debug event %d", in.ID), nil, nil
		}
		res := textResult(e)
		if e.HasImage && !in.NoImage {
			if b, err := os.ReadFile(debugImagePath(e.ID)); err == nil {
				res.Content = append(res.Content, &mcp.ImageContent{Data: b, MIMEType: "image/jpeg"})
			}
		}
		return res, nil, nil
	})
}

// ---- collection: through the REST handlers ----

// apiCall runs one REST request in-process with the MCP caller's credentials
// and turns the answer into a tool result.
func apiCall(ctx context.Context, api http.Handler, req *mcp.CallToolRequest, method, path string, query url.Values, body any) *mcp.CallToolResult {
	var rd *bytes.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	} else {
		rd = bytes.NewReader(nil)
	}
	u := path
	if len(query) > 0 {
		u += "?" + query.Encode()
	}
	r, err := http.NewRequestWithContext(ctx, method, u, rd)
	if err != nil {
		return errResult("%v", err)
	}
	r.Host = "mcp.internal"
	if body != nil {
		r.Header.Set("Content-Type", "application/json")
	}
	if req != nil && req.Extra != nil {
		for _, h := range []string{"X-Upload-Password", "X-Real-IP", "X-Forwarded-For"} {
			if v := req.Extra.Header.Get(h); v != "" {
				r.Header.Set(h, v)
			}
		}
	}
	rec := httptest.NewRecorder()
	api.ServeHTTP(rec, r)
	out := strings.TrimSpace(rec.Body.String())
	if rec.Code >= 400 {
		return errResult("HTTP %d: %s", rec.Code, out)
	}
	if out == "" {
		out = fmt.Sprintf(`{"status":%d}`, rec.Code)
	}
	return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: out}}}
}

func setQ(q url.Values, k, v string) {
	if v = strings.TrimSpace(v); v != "" {
		q.Set(k, v)
	}
}

type cardsIn struct {
	Q       string `json:"q,omitempty" jsonschema:"words that must all occur in name, type line or rules text"`
	Set     string `json:"set,omitempty" jsonschema:"set code"`
	Rarity  string `json:"rarity,omitempty" jsonschema:"common, uncommon, rare, mythic"`
	Color   string `json:"color,omitempty" jsonschema:"W, U, B, R, G, C (colorless) or M (multicolor)"`
	Foil    string `json:"foil,omitempty" jsonschema:"normal, foil or etched"`
	Binder  string `json:"binder,omitempty" jsonschema:"binder name"`
	Type    string `json:"type,omitempty" jsonschema:"card type, e.g. Creature"`
	Subtype string `json:"subtype,omitempty"`
	Sort    string `json:"sort,omitempty" jsonschema:"e.g. name, price-desc, added-desc, released-desc"`
	Offset  int    `json:"offset,omitempty"`
	Limit   int    `json:"limit,omitempty" jsonschema:"default 25, max 500"`
}

type idIn struct {
	ID int64 `json:"id" jsonschema:"collection row id"`
}

type nameIn struct {
	Name string `json:"name" jsonschema:"exact English card name"`
}

type catalogIn struct {
	Name  string `json:"name" jsonschema:"part of an English card name"`
	Limit int    `json:"limit,omitempty"`
}

type qIn struct {
	Q string `json:"q" jsonschema:"search words"`
}

type addIn struct {
	Items []writeItemIn `json:"items" jsonschema:"cards to add"`
}

// writeItemIn mirrors writeItem with optional fields for the schema.
type writeItemIn struct {
	SetCode         string   `json:"setCode" jsonschema:"lowercase set code"`
	CollectorNumber string   `json:"collectorNumber"`
	Quantity        int      `json:"quantity,omitempty" jsonschema:"default 1"`
	Foil            string   `json:"foil,omitempty" jsonschema:"normal (default), foil or etched"`
	Language        string   `json:"language,omitempty" jsonschema:"en (default), de, fr, it, es, pt, ja, ko, ru, zhs, zht"`
	Condition       string   `json:"condition,omitempty" jsonschema:"near_mint (default), excellent, good, light_played, played, poor"`
	BinderName      string   `json:"binderName,omitempty"`
	BinderType      string   `json:"binderType,omitempty" jsonschema:"binder, list or deck - only for a new binder"`
	PurchasePrice   *float64 `json:"purchasePrice,omitempty" jsonschema:"EUR per copy"`
	Grader          string   `json:"grader,omitempty" jsonschema:"PSA, BGS, CGC, ... for a graded copy"`
	Grade           float64  `json:"grade,omitempty"`
	Signed          bool     `json:"signed,omitempty"`
}

type patchIn struct {
	ID              int64    `json:"id" jsonschema:"collection row id"`
	Quantity        *int     `json:"quantity,omitempty" jsonschema:"new quantity; 0 deletes the row"`
	QuantityDelta   *int     `json:"quantityDelta,omitempty" jsonschema:"change of the quantity, e.g. -1"`
	BinderName      *string  `json:"binderName,omitempty"`
	BinderType      *string  `json:"binderType,omitempty"`
	Foil            *string  `json:"foil,omitempty"`
	Language        *string  `json:"language,omitempty"`
	Condition       *string  `json:"condition,omitempty"`
	PurchasePrice   *float64 `json:"purchasePrice,omitempty"`
	SetCode         *string  `json:"setCode,omitempty" jsonschema:"with collectorNumber: change the printing"`
	CollectorNumber *string  `json:"collectorNumber,omitempty"`
	Grader          *string  `json:"grader,omitempty"`
	Grade           *float64 `json:"grade,omitempty"`
	Signed          *bool    `json:"signed,omitempty"`
}

type moveIn struct {
	IDs        []int64 `json:"ids" jsonschema:"collection row ids"`
	BinderName string  `json:"binderName" jsonschema:"target binder"`
	BinderType string  `json:"binderType,omitempty" jsonschema:"binder, list or deck - only for a new binder"`
	Quantity   int     `json:"quantity,omitempty" jsonschema:"move only this many copies of a single row"`
}

type wishIn struct {
	Name            string   `json:"name" jsonschema:"English card name"`
	SetCode         string   `json:"setCode,omitempty" jsonschema:"only when a specific printing is wanted"`
	CollectorNumber string   `json:"collectorNumber,omitempty"`
	TargetEur       *float64 `json:"targetEur,omitempty" jsonschema:"price you would pay"`
	MinCondition    string   `json:"minCondition,omitempty"`
	Note            string   `json:"note,omitempty"`
	Priority        int      `json:"priority,omitempty"`
}

type binderIn struct {
	Name string `json:"name"`
	Type string `json:"type,omitempty" jsonschema:"binder (default), list or deck"`
}

type noIn struct{}

func addCollectionTools(s *mcp.Server, api http.Handler) {
	get := func(name, title, desc string, h func(ctx context.Context, req *mcp.CallToolRequest) *mcp.CallToolResult) {
		mcp.AddTool(s, &mcp.Tool{Name: name, Description: desc, Annotations: readOnly(title)},
			func(ctx context.Context, req *mcp.CallToolRequest, _ noIn) (*mcp.CallToolResult, any, error) {
				return h(ctx, req), nil, nil
			})
	}

	mcp.AddTool(s, &mcp.Tool{
		Name: "collection_search",
		Description: "Cards in the collection, grouped by printing (variants = the collection rows with " +
			"their ids, binder, foil, language, condition, quantity). All filters combine.",
		Annotations: readOnly("Search the collection"),
	}, func(ctx context.Context, req *mcp.CallToolRequest, in cardsIn) (*mcp.CallToolResult, any, error) {
		q := url.Values{}
		setQ(q, "q", in.Q)
		setQ(q, "set", strings.ToLower(in.Set))
		setQ(q, "rarity", in.Rarity)
		setQ(q, "color", in.Color)
		setQ(q, "foil", in.Foil)
		setQ(q, "binder", in.Binder)
		setQ(q, "type", in.Type)
		setQ(q, "subtype", in.Subtype)
		setQ(q, "sort", in.Sort)
		limit := in.Limit
		if limit <= 0 {
			limit = 25
		}
		q.Set("limit", strconv.Itoa(limit))
		if in.Offset > 0 {
			q.Set("offset", strconv.Itoa(in.Offset))
		}
		return apiCall(ctx, api, req, "GET", "/api/cards", q, nil), nil, nil
	})

	mcp.AddTool(s, &mcp.Tool{Name: "collection_row", Description: "One collection row by id.", Annotations: readOnly("Show a collection row")},
		func(ctx context.Context, req *mcp.CallToolRequest, in idIn) (*mcp.CallToolResult, any, error) {
			return apiCall(ctx, api, req, "GET", fmt.Sprintf("/api/collection/cards/%d", in.ID), nil, nil), nil, nil
		})

	get("collection_summary", "Collection summary", "Number of cards and value of the collection.",
		func(ctx context.Context, req *mcp.CallToolRequest) *mcp.CallToolResult {
			return apiCall(ctx, api, req, "GET", "/api/summary", nil, nil)
		})
	get("binders_list", "List binders", "Binders, lists and decks with their card counts and values.",
		func(ctx context.Context, req *mcp.CallToolRequest) *mcp.CallToolResult {
			return apiCall(ctx, api, req, "GET", "/api/binders", nil, nil)
		})
	get("wishlist_list", "List wishlist", "The wishlist with current prices.",
		func(ctx context.Context, req *mcp.CallToolRequest) *mcp.CallToolResult {
			return apiCall(ctx, api, req, "GET", "/api/wishlist", nil, nil)
		})
	get("activity_list", "Activity log", "Recent activity: imports, writes, errors, app crashes.",
		func(ctx context.Context, req *mcp.CallToolRequest) *mcp.CallToolResult {
			return apiCall(ctx, api, req, "GET", "/api/activity", nil, nil)
		})

	mcp.AddTool(s, &mcp.Tool{Name: "catalog_search", Description: "Card names in the whole Scryfall catalog (not only the collection) matching part of a name.", Annotations: readOnly("Search the catalog")},
		func(ctx context.Context, req *mcp.CallToolRequest, in catalogIn) (*mcp.CallToolResult, any, error) {
			q := url.Values{"name": {in.Name}}
			if in.Limit > 0 {
				q.Set("limit", strconv.Itoa(in.Limit))
			}
			return apiCall(ctx, api, req, "GET", "/api/catalog/search", q, nil), nil, nil
		})
	mcp.AddTool(s, &mcp.Tool{Name: "card_printings", Description: "Every printing of a card (set code, collector number, prices) and how many of each are owned.", Annotations: readOnly("Printings of a card")},
		func(ctx context.Context, req *mcp.CallToolRequest, in nameIn) (*mcp.CallToolResult, any, error) {
			return apiCall(ctx, api, req, "GET", "/api/prints", url.Values{"name": {in.Name}}, nil), nil, nil
		})
	mcp.AddTool(s, &mcp.Tool{Name: "decks_search", Description: "Decks holding a card whose name, type line or rules text matches every word.", Annotations: readOnly("Search decks")},
		func(ctx context.Context, req *mcp.CallToolRequest, in qIn) (*mcp.CallToolResult, any, error) {
			return apiCall(ctx, api, req, "GET", "/api/decks/search", url.Values{"q": {in.Q}}, nil), nil, nil
		})

	// ---- writes ----

	mcp.AddTool(s, &mcp.Tool{Name: "collection_add", Description: "Adds cards to the collection. A card that already lies in the binder with the same finish, language and condition is counted up.", Annotations: writing("Add cards", false)},
		func(ctx context.Context, req *mcp.CallToolRequest, in addIn) (*mcp.CallToolResult, any, error) {
			if len(in.Items) == 0 {
				return errResult("no items"), nil, nil
			}
			for i := range in.Items {
				in.Items[i].SetCode = strings.ToLower(in.Items[i].SetCode)
				if in.Items[i].Quantity == 0 {
					in.Items[i].Quantity = 1
				}
			}
			return apiCall(ctx, api, req, "POST", "/api/collection/cards", nil, in), nil, nil
		})
	mcp.AddTool(s, &mcp.Tool{Name: "collection_update", Description: "Changes one collection row: quantity, binder, finish, language, condition, purchase price, printing, grading. A changed binder/finish/language/condition may merge it into an existing row (mergedInto).", Annotations: writing("Change a collection row", true)},
		func(ctx context.Context, req *mcp.CallToolRequest, in patchIn) (*mcp.CallToolResult, any, error) {
			id := in.ID
			in.ID = 0
			b, _ := json.Marshal(in)
			var patch map[string]any
			_ = json.Unmarshal(b, &patch)
			delete(patch, "id")
			return apiCall(ctx, api, req, "PATCH", fmt.Sprintf("/api/collection/cards/%d", id), nil, patch), nil, nil
		})
	mcp.AddTool(s, &mcp.Tool{Name: "collection_delete", Description: "Deletes one collection row with all its copies.", Annotations: writing("Delete a collection row", true)},
		func(ctx context.Context, req *mcp.CallToolRequest, in idIn) (*mcp.CallToolResult, any, error) {
			return apiCall(ctx, api, req, "DELETE", fmt.Sprintf("/api/collection/cards/%d", in.ID), nil, nil), nil, nil
		})
	mcp.AddTool(s, &mcp.Tool{Name: "collection_move", Description: "Moves collection rows into a binder (created if missing).", Annotations: writing("Move cards", false)},
		func(ctx context.Context, req *mcp.CallToolRequest, in moveIn) (*mcp.CallToolResult, any, error) {
			return apiCall(ctx, api, req, "POST", "/api/collection/move", nil, in), nil, nil
		})
	mcp.AddTool(s, &mcp.Tool{Name: "binder_create", Description: "Creates an empty binder, list or deck.", Annotations: writing("Create a binder", false)},
		func(ctx context.Context, req *mcp.CallToolRequest, in binderIn) (*mcp.CallToolResult, any, error) {
			return apiCall(ctx, api, req, "POST", "/api/binders", nil, in), nil, nil
		})
	mcp.AddTool(s, &mcp.Tool{Name: "wishlist_add", Description: "Puts a card on the wishlist (or updates its entry).", Annotations: writing("Add to wishlist", false)},
		func(ctx context.Context, req *mcp.CallToolRequest, in wishIn) (*mcp.CallToolResult, any, error) {
			in.SetCode = strings.ToLower(in.SetCode)
			return apiCall(ctx, api, req, "POST", "/api/wishlist", nil, in), nil, nil
		})
	mcp.AddTool(s, &mcp.Tool{Name: "wishlist_remove", Description: "Takes a card off the wishlist.", Annotations: writing("Remove from wishlist", true)},
		func(ctx context.Context, req *mcp.CallToolRequest, in nameIn) (*mcp.CallToolResult, any, error) {
			return apiCall(ctx, api, req, "DELETE", "/api/wishlist/"+url.PathEscape(in.Name), nil, nil), nil, nil
		})
}
