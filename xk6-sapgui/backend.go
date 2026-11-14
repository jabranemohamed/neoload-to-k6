package sapgui

import (
	"fmt"
	"strconv"
	"strings"
)

// Action is one NeoLoad SAP action: type without the "Sap" prefix (SetText, Press, Click…), object id
// relative to the session and the NeoLoad parameters (value, key, row, column, caretPosition…).
type Action struct {
	Type   string
	ID     string
	Params map[string]string
}

// Info is the SAP GUI session information after an action (GuiSessionInfo).
type Info struct {
	Transaction  string
	Program      string
	Screen       int
	User         string
	ResponseTime float64 // ms, last server communication
	RoundTrips   int     // round trips of the last server communication
}

// Conn is an open SAP connection with its first session.
type Conn interface {
	// Do plays one action and returns its result, the SAP GUI type of the object and the session info.
	Do(a Action) (Result, string, Info, error)
	Info() Info
	// Screenshot saves the main window (SAPGUI_SCREENSHOT_DIR) and returns the file, or "".
	Screenshot() string
	Close()
}

// vKeys: SAP GUI virtual keys (sendVKey) by NeoLoad key name.
var vKeys = map[string]int{
	"enter": 0, "f1": 1, "f2": 2, "f3": 3, "f4": 4, "f5": 5, "f6": 6, "f7": 7, "f8": 8, "f9": 9, "f10": 10,
	"f11": 11, "ctrl+s": 11, "f12": 12, "esc": 12, "escape": 12,
	"shift+f1": 13, "shift+f2": 14, "shift+f3": 15, "shift+f4": 16, "shift+f5": 17, "shift+f6": 18,
	"shift+f7": 19, "shift+f8": 20, "shift+f9": 21, "shift+ctrl+0": 22, "shift+f11": 23, "shift+f12": 24,
	"ctrl+f1": 25, "ctrl+f2": 26, "ctrl+f3": 27, "ctrl+f4": 28, "ctrl+f5": 29, "ctrl+f6": 30, "ctrl+f7": 31,
	"ctrl+f8": 32, "ctrl+f9": 33, "ctrl+f10": 34, "ctrl+f11": 35, "ctrl+f12": 36,
	"ctrl+shift+f1": 37, "ctrl+shift+f2": 38, "ctrl+shift+f3": 39, "ctrl+shift+f4": 40, "ctrl+shift+f5": 41,
	"ctrl+shift+f6": 42, "ctrl+shift+f7": 43, "ctrl+shift+f8": 44, "ctrl+shift+f9": 45, "ctrl+shift+f10": 46,
	"ctrl+shift+f11": 47, "ctrl+shift+f12": 48,
	"ctrl+e": 70, "ctrl+f": 71, "ctrl+/": 72, "ctrl+\\": 73, "ctrl+n": 74, "ctrl+o": 75, "ctrl+x": 76,
	"ctrl+c": 77, "ctrl+v": 78, "ctrl+z": 79, "ctrl+pageup": 80, "pageup": 81, "pagedown": 82,
	"ctrl+pagedown": 83, "ctrl+g": 84, "ctrl+r": 85, "ctrl+p": 86,
}

// VKey converts a NeoLoad key ("Enter", "F4", "Shift+F3", "Maj+F3", or a number) to a SAP virtual key.
func VKey(key string) (int, error) {
	k := strings.ToLower(strings.ReplaceAll(strings.TrimSpace(key), " ", ""))
	if k == "" {
		return 0, nil
	}
	if n, err := strconv.Atoi(k); err == nil {
		return n, nil
	}
	k = strings.NewReplacer("maj+", "shift+", "strg+", "ctrl+", "control+", "ctrl+", "entrée", "enter", "entree", "enter").Replace(k)
	if n, ok := vKeys[k]; ok {
		return n, nil
	}
	return 0, fmt.Errorf("unknown SAP key %q", key)
}

// windowOf returns the window part of an object id: "wnd[1]/usr/btnX" → "wnd[1]".
func windowOf(id string) string {
	if strings.HasPrefix(id, "wnd[") {
		if i := strings.Index(id, "]"); i > 0 {
			return id[:i+1]
		}
	}
	return "wnd[0]"
}
