//go:build !windows

package sapgui

import "fmt"

// comAvailable: the SAP GUI Scripting API (COM) only exists on Windows; other systems simulate.
const comAvailable = false

func connectCOM(string, map[string]string, func(string) string) (Conn, error) {
	return nil, fmt.Errorf("SAP GUI Scripting needs Windows with SAP GUI (use SAPGUI_MODE=simulate elsewhere)")
}
