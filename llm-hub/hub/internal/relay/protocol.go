// protocol.go — the tunnel frame codec (§11.3, B.21). One
// json.Marshal / json.Unmarshal per frame; the frames are small and
// this is not the proxy hot path.

package relay

import (
	"encoding/json"
	"fmt"
)

// frameEnvelope reads the "type" discriminator of one frame.
type frameEnvelope struct {
	Type string `json:"type"`
}

// encodeFrame marshals one frame (the types of types.go) to a JSON
// text message.
func encodeFrame(v any) ([]byte, error) {
	data, err := json.Marshal(v)
	if err != nil {
		return nil, fmt.Errorf("relay: encode frame: %w", err)
	}
	return data, nil
}

// decodeFrame parses one JSON text message into the typed frame named
// by its "type" field. Unknown types and malformed JSON are errors —
// the caller decides whether to drop or to treat the frame as fatal.
func decodeFrame(data []byte) (any, error) {
	var env frameEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return nil, fmt.Errorf("relay: frame is not valid JSON: %w", err)
	}
	var (
		v   any
		err error
	)
	switch env.Type {
	case "hello":
		var f HelloFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "welcome":
		var f WelcomeFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "ping":
		var f PingFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "pong":
		var f PongFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "http":
		var f HTTPFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "http_resp":
		var f RespFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "body":
		var f BodyFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "end":
		var f EndFrame
		err = json.Unmarshal(data, &f)
		v = &f
	default:
		return nil, fmt.Errorf("relay: unknown frame type %q", env.Type)
	}
	if err != nil {
		return nil, fmt.Errorf("relay: decode %s frame: %w", env.Type, err)
	}
	return v, nil
}
