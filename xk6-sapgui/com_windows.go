//go:build windows

package sapgui

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	ole "github.com/go-ole/go-ole"
	"github.com/go-ole/go-ole/oleutil"
)

const comAvailable = true

// comConn: one SAP connection, driven from its own OS thread (COM apartment), so that the VUs of a
// k6 process work in parallel. Every call is sent to that thread and waited for.
type comConn struct {
	calls   chan func()
	conn    *ole.IDispatch
	session *ole.IDispatch
	info    Info
	env     func(string) string
}

// connectCOM opens a connection with SAP GUI:
//   - SAP Logon (default): the running SAP Logon (started if needed: SAPGUI_LOGON_EXE) through the ROT
//     (SapROTWr.SapROTWrapper → "SAPGUI" → GetScriptingEngine);
//   - SAPGUI_ENGINE=control: an in-process scripting engine (SapGui.ScriptingCtrl.1). The NeoLoad
//     noGuiMode parameter is passed by the script but does not change the engine.
//
// The connection string (NeoLoad connectionString) is opened with OpenConnectionByConnectionString,
// a SAP Logon entry (connectionName) with OpenConnection.
func connectCOM(cs string, opts map[string]string, env func(string) string) (Conn, error) {
	c := &comConn{calls: make(chan func()), env: env}
	ready := make(chan error)
	go c.loop(ready, cs, opts)
	if err := <-ready; err != nil {
		return nil, err
	}
	return c, nil
}

func (c *comConn) loop(ready chan<- error, cs string, opts map[string]string) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if err := ole.CoInitializeEx(0, ole.COINIT_MULTITHREADED); err != nil {
		if oe, ok := err.(*ole.OleError); !ok || oe.Code() != 1 { // S_FALSE: already initialised
			ready <- fmt.Errorf("CoInitializeEx: %w", err)
			return
		}
	}
	defer ole.CoUninitialize()
	if err := c.open(cs, opts); err != nil {
		ready <- err
		return
	}
	ready <- nil
	for f := range c.calls {
		f()
	}
}

func (c *comConn) run(f func()) {
	done := make(chan struct{})
	c.calls <- func() { defer close(done); f() }
	<-done
}

func (c *comConn) open(cs string, opts map[string]string) error {
	app, err := engine(opts, c.env)
	if err != nil {
		return err
	}
	var v *ole.VARIANT
	switch {
	case cs != "":
		v, err = oleutil.CallMethod(app, "OpenConnectionByConnectionString", cs, true)
	case opts["connectionName"] != "":
		v, err = oleutil.CallMethod(app, "OpenConnection", opts["connectionName"], true)
	default:
		return fmt.Errorf("no connection string nor connectionName")
	}
	if err != nil {
		return fmt.Errorf("open connection: %w (is scripting enabled on the SAP server and in SAP GUI options?)", err)
	}
	c.conn = v.ToIDispatch()
	if c.conn == nil {
		return fmt.Errorf("open connection returned nothing (scripting disabled?)")
	}
	sv, err := oleutil.GetProperty(c.conn, "Children", 0)
	if err != nil || sv.ToIDispatch() == nil {
		if children, e2 := oleutil.GetProperty(c.conn, "Children"); e2 == nil {
			sv, err = oleutil.CallMethod(children.ToIDispatch(), "ElementAt", 0)
		}
	}
	if err != nil || sv == nil || sv.ToIDispatch() == nil {
		return fmt.Errorf("no session on the new connection: %v", err)
	}
	c.session = sv.ToIDispatch()
	c.readInfo()
	return nil
}

// engine returns the GuiApplication object.
func engine(opts map[string]string, env func(string) string) (*ole.IDispatch, error) {
	if strings.EqualFold(env("SAPGUI_ENGINE"), "control") {
		unk, err := oleutil.CreateObject("SapGui.ScriptingCtrl.1")
		if err != nil {
			return nil, fmt.Errorf("SapGui.ScriptingCtrl.1: %w (SAP GUI with scripting installed?)", err)
		}
		return unk.QueryInterface(ole.IID_IDispatch)
	}
	unk, err := oleutil.CreateObject("SapROTWr.SapROTWrapper")
	if err != nil {
		return nil, fmt.Errorf("SapROTWr.SapROTWrapper: %w (SAP GUI for Windows installed?)", err)
	}
	rot, err := unk.QueryInterface(ole.IID_IDispatch)
	if err != nil {
		return nil, err
	}
	started := false
	deadline := time.Now().Add(90 * time.Second)
	for {
		if v, err := oleutil.CallMethod(rot, "GetROTEntry", "SAPGUI"); err == nil && v.VT == ole.VT_DISPATCH && v.ToIDispatch() != nil {
			ev, err := oleutil.CallMethod(v.ToIDispatch(), "GetScriptingEngine")
			if err != nil {
				return nil, fmt.Errorf("GetScriptingEngine: %w (scripting disabled in SAP GUI options?)", err)
			}
			return ev.ToIDispatch(), nil
		}
		if !started {
			exe := logonExe(env)
			if exe == "" {
				return nil, fmt.Errorf("SAP Logon is not running and saplogon.exe was not found (set SAPGUI_LOGON_EXE)")
			}
			if err := exec.Command(exe).Start(); err != nil {
				return nil, fmt.Errorf("start %s: %w", exe, err)
			}
			started = true
		}
		if time.Now().After(deadline) {
			return nil, fmt.Errorf("SAP Logon did not register in the ROT within 90 s")
		}
		time.Sleep(time.Second)
	}
}

func logonExe(env func(string) string) string {
	if p := env("SAPGUI_LOGON_EXE"); p != "" {
		return p
	}
	for _, p := range []string{
		`C:\Program Files\SAP\FrontEnd\SAPGUI\saplogon.exe`,
		`C:\Program Files (x86)\SAP\FrontEnd\SAPgui\saplogon.exe`,
	} {
		if _, err := os.Stat(p); err == nil {
			return p
		}
	}
	return ""
}

func (c *comConn) Do(a Action) (res Result, typ string, info Info, err error) {
	c.run(func() {
		defer func() {
			if r := recover(); r != nil {
				err = fmt.Errorf("%v", r)
			}
		}()
		res, typ, err = c.do(a)
		c.readInfo()
		info = c.info
	})
	return
}

func (c *comConn) find(id string, raise bool) (*ole.IDispatch, error) {
	var v *ole.VARIANT
	var err error
	if raise {
		v, err = oleutil.CallMethod(c.session, "FindById", id)
	} else {
		v, err = oleutil.CallMethod(c.session, "FindById", id, false)
	}
	if err != nil {
		return nil, fmt.Errorf("object not found: %s (%v)", id, err)
	}
	if v.VT != ole.VT_DISPATCH || v.ToIDispatch() == nil {
		return nil, nil
	}
	return v.ToIDispatch(), nil
}

func get(d *ole.IDispatch, name string) string {
	v, err := oleutil.GetProperty(d, name)
	if err != nil || v == nil {
		return ""
	}
	if s, ok := v.Value().(string); ok {
		return s
	}
	return fmt.Sprint(v.Value())
}

func callErr(d *ole.IDispatch, name string, args ...any) error {
	_, err := oleutil.CallMethod(d, name, args...)
	if err != nil {
		return fmt.Errorf("%s: %w", name, err)
	}
	return nil
}

func putErr(d *ole.IDispatch, name string, args ...any) error {
	_, err := oleutil.PutProperty(d, name, args...)
	if err != nil {
		return fmt.Errorf("%s: %w", name, err)
	}
	return nil
}

func num(s string) int { n, _ := strconv.Atoi(strings.TrimSpace(s)); return n }

func (c *comConn) do(a Action) (Result, string, error) {
	p := a.Params
	switch a.Type {
	case "IsAvailable":
		o, err := c.find(a.ID, false)
		if err != nil {
			return Result{}, "", err
		}
		return Result{Text: strconv.FormatBool(o != nil)}, "", nil
	}
	o, err := c.find(a.ID, true)
	if err != nil {
		return Result{}, "", err
	}
	if o == nil {
		return Result{}, "", fmt.Errorf("object not found: %s", a.ID)
	}
	defer o.Release()
	typ := get(o, "Type")
	sub := ""
	if typ == "GuiShell" {
		sub = get(o, "SubType")
	}
	grid := sub == "GridView"
	tree := sub == "Tree"
	cell := p["row"] != "" && p["column"] != ""

	switch a.Type {
	case "SetText":
		if grid && cell {
			return Result{}, typ, callErr(o, "ModifyCell", num(p["row"]), p["column"], p["value"])
		}
		return Result{}, typ, putErr(o, "Text", p["value"])
	case "Focus":
		if grid && cell {
			return Result{}, typ, callErr(o, "SetCurrentCell", num(p["row"]), p["column"])
		}
		if err := callErr(o, "SetFocus"); err != nil {
			return Result{}, typ, err
		}
		if p["caretPosition"] != "" {
			return Result{}, typ, putErr(o, "CaretPosition", num(p["caretPosition"]))
		}
		return Result{}, typ, nil
	case "Press":
		k, err := VKey(p["key"])
		if err != nil {
			return Result{}, typ, err
		}
		w := o
		if !strings.Contains(typ, "Window") {
			w, err = c.find(windowOf(a.ID), true)
			if err != nil {
				return Result{}, typ, err
			}
			defer w.Release()
		}
		return Result{}, typ, callErr(w, "SendVKey", k)
	case "Click":
		return Result{}, typ, c.click(o, typ, sub, p)
	case "DoubleClick":
		switch {
		case grid:
			if cell {
				if err := callErr(o, "SetCurrentCell", num(p["row"]), p["column"]); err != nil {
					return Result{}, typ, err
				}
			}
			return Result{}, typ, callErr(o, "DoubleClickCurrentCell")
		case tree && p["itemName"] != "":
			return Result{}, typ, callErr(o, "DoubleClickItem", p["nodeKey"], p["itemName"])
		case tree:
			return Result{}, typ, callErr(o, "DoubleClickNode", p["nodeKey"])
		}
		if err := callErr(o, "SetFocus"); err != nil {
			return Result{}, typ, err
		}
		w, err := c.find(windowOf(a.ID), true)
		if err != nil {
			return Result{}, typ, err
		}
		defer w.Release()
		return Result{}, typ, callErr(w, "SendVKey", 2) // F2 = double click in SAP GUI
	case "RightClick":
		switch {
		case grid && cell:
			if err := callErr(o, "SetCurrentCell", num(p["row"]), p["column"]); err != nil {
				return Result{}, typ, err
			}
			return Result{}, typ, callErr(o, "ContextMenu")
		case tree && p["itemName"] != "":
			return Result{}, typ, callErr(o, "ItemContextMenu", p["nodeKey"], p["itemName"])
		case tree:
			return Result{}, typ, callErr(o, "NodeContextMenu", p["nodeKey"])
		}
		return Result{}, typ, callErr(o, "ShowContextMenu")
	case "Select":
		return Result{}, typ, c.selectAction(o, typ, sub, p, true)
	case "Unselect":
		return Result{}, typ, c.selectAction(o, typ, sub, p, false)
	case "Expand":
		return Result{}, typ, callErr(o, "ExpandNode", p["nodeKey"])
	case "Collapse":
		return Result{}, typ, callErr(o, "CollapseNode", p["nodeKey"])
	case "Resize":
		return Result{}, typ, callErr(o, "ResizeWorkingPane", num(p["width"]), num(p["height"]), false)
	case "Event":
		m := p["method"]
		if m == "" {
			return Result{}, typ, fmt.Errorf("SapEvent: option 'method' required")
		}
		var args []any
		for _, s := range strings.Split(p["args"], ",") {
			if s = strings.TrimSpace(s); s != "" {
				args = append(args, s)
			}
		}
		return Result{}, typ, callErr(o, m, args...)
	case "Read":
		switch {
		case typ == "GuiStatusbar":
			return Result{Text: get(o, "Text"), Type: messageType(get(o, "MessageType"))}, typ, nil
		case grid && cell:
			v, err := oleutil.CallMethod(o, "GetCellValue", num(p["row"]), p["column"])
			if err != nil {
				return Result{}, typ, err
			}
			return Result{Text: v.ToString()}, typ, nil
		case tree && p["itemName"] != "":
			v, err := oleutil.CallMethod(o, "GetItemText", p["nodeKey"], p["itemName"])
			if err != nil {
				return Result{}, typ, err
			}
			return Result{Text: v.ToString()}, typ, nil
		case tree && p["nodeKey"] != "":
			v, err := oleutil.CallMethod(o, "GetNodeTextByKey", p["nodeKey"])
			if err != nil {
				return Result{}, typ, err
			}
			return Result{Text: v.ToString()}, typ, nil
		}
		return Result{Text: get(o, "Text")}, typ, nil
	case "IsChangeable":
		return Result{Text: strings.ToLower(get(o, "Changeable"))}, typ, nil
	case "IsSelected":
		return Result{Text: strings.ToLower(get(o, "Selected"))}, typ, nil
	case "Close":
		return Result{}, typ, callErr(o, "Close")
	}
	return Result{}, typ, fmt.Errorf("action %s not supported", a.Type)
}

func (c *comConn) click(o *ole.IDispatch, typ, sub string, p map[string]string) error {
	switch typ {
	case "GuiButton":
		return callErr(o, "Press")
	case "GuiRadioButton", "GuiTab", "GuiMenu", "GuiContextMenu":
		return callErr(o, "Select")
	case "GuiCheckBox":
		return putErr(o, "Selected", !strings.EqualFold(get(o, "Selected"), "true"))
	case "GuiShell":
		switch {
		case p["toolbarContextButton"] != "":
			if err := callErr(o, "PressToolbarContextButton", p["toolbarContextButton"]); err != nil {
				return err
			}
			return c.contextItem(o, p)
		case p["contextButton"] != "":
			if err := callErr(o, "PressContextButton", p["contextButton"]); err != nil {
				return err
			}
			return c.contextItem(o, p)
		case p["toolbarButton"] != "":
			return callErr(o, "PressToolbarButton", p["toolbarButton"])
		case p["contextMenuItem"] != "" || p["contextMenuItemText"] != "" || p["contextMenuItemPosition"] != "":
			return c.contextItem(o, p)
		case p["menuItem"] != "":
			return callErr(o, "SelectContextMenuItem", p["menuItem"])
		case sub == "Tree" && strings.EqualFold(p["clickLink"], "true"):
			return callErr(o, "ClickLink", p["nodeKey"], p["itemName"])
		case sub == "Tree" && strings.EqualFold(p["buttonPress"], "true"):
			return callErr(o, "PressButton", p["nodeKey"], p["itemName"])
		case sub == "Tree" && p["changeCheckbox"] != "":
			return callErr(o, "ChangeCheckbox", p["nodeKey"], p["itemName"], strings.EqualFold(p["changeCheckbox"], "true"))
		case sub == "Tree" && p["nodeKey"] != "":
			return callErr(o, "SelectNode", p["nodeKey"])
		case sub == "GridView" && p["modifyCheckbox"] != "":
			return callErr(o, "ModifyCheckbox", num(p["row"]), p["column"], strings.EqualFold(p["modifyCheckbox"], "true"))
		case sub == "GridView":
			if p["row"] != "" && p["column"] != "" {
				if err := callErr(o, "SetCurrentCell", num(p["row"]), p["column"]); err != nil {
					return err
				}
			}
			if strings.EqualFold(p["buttonPress"], "true") {
				return callErr(o, "PressButtonCurrentCell")
			}
			return callErr(o, "ClickCurrentCell")
		case sub == "Picture":
			return callErr(o, "Click", num(p["x"]), num(p["y"]))
		}
		return callErr(o, "SetFocus")
	}
	// labels, fields: a click puts the focus
	if err := callErr(o, "Press"); err == nil {
		return nil
	}
	return callErr(o, "SetFocus")
}

func (c *comConn) contextItem(o *ole.IDispatch, p map[string]string) error {
	switch {
	case p["contextMenuItem"] != "":
		return callErr(o, "SelectContextMenuItem", p["contextMenuItem"])
	case p["contextMenuItemText"] != "":
		return callErr(o, "SelectContextMenuItemByText", p["contextMenuItemText"])
	case p["contextMenuItemPosition"] != "":
		return callErr(o, "SelectContextMenuItemByPosition", p["contextMenuItemPosition"])
	}
	return nil
}

func (c *comConn) selectAction(o *ole.IDispatch, typ, sub string, p map[string]string, on bool) error {
	switch typ {
	case "GuiCheckBox":
		v := on && !strings.EqualFold(p["optionValue"], "false")
		return putErr(o, "Selected", v)
	case "GuiComboBox":
		if err := putErr(o, "Key", p["optionValue"]); err != nil {
			return putErr(o, "Value", p["optionValue"])
		}
		return nil
	case "GuiRadioButton", "GuiTab", "GuiMenu":
		return callErr(o, "Select")
	case "GuiTableControl":
		if p["absoluteRow"] != "" {
			r, err := oleutil.CallMethod(o, "GetAbsoluteRow", num(p["absoluteRow"]))
			if err != nil {
				return err
			}
			return putErr(r.ToIDispatch(), "Selected", on)
		}
		if p["firstVisibleRow"] != "" {
			v, err := oleutil.GetProperty(o, "VerticalScrollbar")
			if err != nil {
				return err
			}
			return putErr(v.ToIDispatch(), "Position", num(p["firstVisibleRow"]))
		}
	case "GuiShell":
		switch sub {
		case "GridView":
			if !on {
				return callErr(o, "ClearSelection")
			}
			if strings.EqualFold(p["all"], "true") {
				return callErr(o, "SelectAll")
			}
			if p["pressColumnHeader"] != "" {
				return callErr(o, "PressColumnHeader", p["pressColumnHeader"])
			}
			if p["firstVisibleRow"] != "" {
				if err := putErr(o, "FirstVisibleRow", num(p["firstVisibleRow"])); err != nil {
					return err
				}
			}
			if p["currentCellRow"] != "" || p["currentCellColumn"] != "" {
				if p["currentCellColumn"] != "" {
					if err := callErr(o, "SetCurrentCell", num(p["currentCellRow"]), p["currentCellColumn"]); err != nil {
						return err
					}
				} else if err := putErr(o, "CurrentCellRow", num(p["currentCellRow"])); err != nil {
					return err
				}
			}
			if p["rows"] != "" {
				if err := putErr(o, "SelectedRows", p["rows"]); err != nil {
					return err
				}
			}
			if p["value"] != "" && p["column"] != "" {
				if err := callErr(o, "ModifyCell", num(p["row"]), p["column"], p["value"]); err != nil {
					return err
				}
			}
			if strings.EqualFold(p["selectionChanged"], "true") {
				return callErr(o, "SelectionChanged")
			}
			return nil
		case "Tree":
			if !on {
				return callErr(o, "UnselectNode", p["nodeKey"])
			}
			if strings.EqualFold(p["topNode"], "true") {
				return putErr(o, "TopNode", p["nodeKey"])
			}
			if p["itemName"] != "" {
				return callErr(o, "SelectItem", p["nodeKey"], p["itemName"])
			}
			return callErr(o, "SelectNode", p["nodeKey"])
		case "Calendar":
			return putErr(o, "SelectionInterval", p["selectionInterval"])
		case "TextEdit":
			return callErr(o, "SetSelectionIndexes", num(p["start"]), num(p["end"]))
		}
	}
	if p["optionValue"] != "" {
		return putErr(o, "Key", p["optionValue"])
	}
	return callErr(o, "Select")
}

func messageType(t string) string {
	switch strings.ToUpper(t) {
	case "S":
		return "Success"
	case "W":
		return "Warning"
	case "E":
		return "Error"
	case "A":
		return "Abort"
	case "I":
		return "Information"
	}
	return t
}

func (c *comConn) readInfo() {
	v, err := oleutil.GetProperty(c.session, "Info")
	if err != nil || v.ToIDispatch() == nil {
		return
	}
	d := v.ToIDispatch()
	defer d.Release()
	c.info = Info{
		Transaction:  get(d, "Transaction"),
		Program:      get(d, "Program"),
		Screen:       num(get(d, "ScreenNumber")),
		User:         get(d, "User"),
		ResponseTime: float64(num(get(d, "ResponseTime"))),
		RoundTrips:   num(get(d, "RoundTrips")),
	}
}

func (c *comConn) Info() Info { return c.info }

// Screenshot saves wnd[0] in SAPGUI_SCREENSHOT_DIR (like NeoLoad, which takes screenshots on errors).
func (c *comConn) Screenshot() (file string) {
	dir := c.env("SAPGUI_SCREENSHOT_DIR")
	if dir == "" {
		return ""
	}
	c.run(func() {
		defer func() { _ = recover() }()
		w, err := c.find("wnd[0]", true)
		if err != nil || w == nil {
			return
		}
		defer w.Release()
		_ = os.MkdirAll(dir, 0o755)
		f := filepath.Join(dir, fmt.Sprintf("sap-error-%d.png", time.Now().UnixNano()))
		if _, err := oleutil.CallMethod(w, "HardCopy", f, 2); err == nil {
			file = f
		}
	})
	return
}

func (c *comConn) Close() {
	c.run(func() {
		defer func() { _ = recover() }()
		if c.conn != nil {
			_, _ = oleutil.CallMethod(c.conn, "CloseConnection")
			c.conn.Release()
			c.conn = nil
		}
	})
	close(c.calls)
}
