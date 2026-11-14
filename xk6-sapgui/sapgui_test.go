package sapgui

import "testing"

func TestVKey(t *testing.T) {
	for key, want := range map[string]int{"Enter": 0, "F2": 2, "F4": 4, "F8": 8, "Shift+F3": 15, "Maj+F3": 15, "Ctrl+F9": 33, "3": 3} {
		got, err := VKey(key)
		if err != nil || got != want {
			t.Errorf("VKey(%q) = %d, %v; want %d", key, got, err, want)
		}
	}
	if _, err := VKey("Hyper+Q"); err == nil {
		t.Error("unknown key accepted")
	}
}

func TestRelativeID(t *testing.T) {
	for in, want := range map[string]string{
		"ses[0]/wnd[0]/usr/txtRSYST-BNAME":         "wnd[0]/usr/txtRSYST-BNAME",
		"/app/con[0]/ses[0]/wnd[1]/usr/btnSPOP-OPT": "wnd[1]/usr/btnSPOP-OPT",
		"wnd[0]/sbar":                               "wnd[0]/sbar",
		"ses[0]/":                                   "",
	} {
		if got := relativeID(in); got != want {
			t.Errorf("relativeID(%q) = %q; want %q", in, got, want)
		}
	}
	if windowOf("wnd[1]/usr/btnX") != "wnd[1]" || windowOf("x") != "wnd[0]" {
		t.Error("windowOf")
	}
}

func TestSimulation(t *testing.T) {
	env := map[string]string{"SAPGUI_SIM_FAIL": "GRID"}
	c, err := connectSimulated("/H/host/S/3200", nil, func(string, ...any) {}, func(k string) string { return env[k] })
	if err != nil {
		t.Fatal(err)
	}
	if _, typ, info, err := c.Do(Action{Type: "Press", ID: "wnd[0]", Params: map[string]string{"key": "Enter"}}); err != nil || info.RoundTrips != 1 || typ != "GuiFrameWindow" {
		t.Errorf("press: %v %v %q", err, info, typ)
	}
	if _, _, _, err := c.Do(Action{Type: "Click", ID: "wnd[0]/usr/cntlGRID1/shell"}); err == nil {
		t.Error("SAPGUI_SIM_FAIL ignored")
	}
	if r, _, _, _ := c.Do(Action{Type: "Read", ID: "wnd[0]/sbar"}); r.Type != "Success" {
		t.Errorf("read: %+v", r)
	}
	c.Close()
	if _, _, _, err := c.Do(Action{Type: "Click", ID: "wnd[0]/tbar[0]/btn[0]"}); err == nil {
		t.Error("closed connection accepted an action")
	}
}
