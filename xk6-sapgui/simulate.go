package sapgui

import (
	"fmt"
	"math/rand"
	"strconv"
	"strings"
	"time"
)

// Simulation backend (SAPGUI_MODE=simulate, or any OS other than Windows): every action is checked
// and logged, nothing is sent to SAP. SAPGUI_SIM_FAIL=<text> makes the actions whose object id
// contains <text> fail (to test the Try…Catch of a script); SAPGUI_SIM_DELAY_MS adds a delay.
type simConn struct {
	cs     string
	logf   func(string, ...any)
	failOn string
	delay  time.Duration
	info   Info
	closed bool
}

func connectSimulated(cs string, opts map[string]string, logf func(string, ...any), env func(string) string) (Conn, error) {
	if cs == "" && opts["connectionName"] == "" {
		return nil, fmt.Errorf("no connection string nor connectionName")
	}
	if f := env("SAPGUI_SIM_FAIL"); f == "connect" {
		return nil, fmt.Errorf("simulated connection failure (SAPGUI_SIM_FAIL=connect)")
	}
	d, _ := strconv.Atoi(env("SAPGUI_SIM_DELAY_MS"))
	target := cs
	if target == "" {
		target = opts["connectionName"]
	}
	logf("sapgui[simulate] connect %s", target)
	return &simConn{cs: cs, logf: logf, failOn: env("SAPGUI_SIM_FAIL"), delay: time.Duration(d) * time.Millisecond,
		info: Info{Transaction: "S000", Program: "SAPMSYST", Screen: 20}}, nil
}

func (c *simConn) Do(a Action) (Result, string, Info, error) {
	if c.closed {
		return Result{}, "", c.info, fmt.Errorf("connection closed")
	}
	if c.delay > 0 {
		time.Sleep(c.delay)
	}
	typ := simType(a.ID)
	if a.ID == "" && a.Type != "Close" {
		return Result{}, typ, c.info, fmt.Errorf("empty object id")
	}
	if !strings.HasPrefix(a.ID, "wnd[") {
		return Result{}, typ, c.info, fmt.Errorf("object id %q does not start with wnd[n]", a.ID)
	}
	if c.failOn != "" && c.failOn != "connect" && strings.Contains(a.ID, c.failOn) {
		return Result{}, typ, c.info, fmt.Errorf("simulated failure: object not found (SAPGUI_SIM_FAIL=%s)", c.failOn)
	}
	var res Result
	switch a.Type {
	case "Press":
		if _, err := VKey(a.Params["key"]); err != nil {
			return res, typ, c.info, err
		}
		c.roundTrip()
	case "Click", "DoubleClick":
		c.roundTrip()
	case "SetText":
		if a.Params["value"] == "" && strings.Contains(a.ID, "/pwd") {
			c.logf("sapgui[simulate] warning: empty password for %s (set SAP_PASSWORD)", a.ID)
		}
		if a.ID == "wnd[0]/tbar[0]/okcd" {
			c.info.Transaction = strings.TrimPrefix(strings.ToUpper(a.Params["value"]), "/N")
		}
	case "Read":
		res = Result{Text: "simulation", Type: "Success"}
	case "IsAvailable", "IsChangeable", "IsSelected":
		res = Result{Text: "true"}
	default:
		c.info.RoundTrips = 0
	}
	shown := make([]string, 0, len(a.Params))
	for k, v := range a.Params {
		if k == "value" && strings.Contains(a.ID, "/pwd") {
			v = "******"
		}
		shown = append(shown, k+"="+v)
	}
	c.logf("sapgui[simulate] %s %s %s", a.Type, a.ID, strings.Join(shown, " "))
	return res, typ, c.info, nil
}

func (c *simConn) roundTrip() {
	c.info.RoundTrips = 1
	c.info.ResponseTime = float64(50 + rand.Intn(200))
}

func (c *simConn) Info() Info        { return c.info }
func (c *simConn) Screenshot() string { return "" }
func (c *simConn) Close() {
	if !c.closed {
		c.closed = true
		c.logf("sapgui[simulate] connection closed")
	}
}

// simType guesses the SAP GUI type from the id prefix (txt → GuiTextField…), for the metrics tags.
func simType(id string) string {
	last := id[strings.LastIndex(id, "/")+1:]
	prefixes := []struct{ p, t string }{{"ctxt", "GuiCTextField"}, {"txt", "GuiTextField"}, {"pwd", "GuiPasswordField"},
		{"btn", "GuiButton"}, {"rad", "GuiRadioButton"}, {"chk", "GuiCheckBox"}, {"cmb", "GuiComboBox"},
		{"tabp", "GuiTab"}, {"lbl", "GuiLabel"}, {"okcd", "GuiOkCodeField"}, {"sbar", "GuiStatusbar"},
		{"shell", "GuiShell"}, {"wnd", "GuiFrameWindow"}, {"menu", "GuiMenu"}}
	for _, p := range prefixes {
		if strings.HasPrefix(last, p.p) {
			return p.t
		}
	}
	return ""
}
