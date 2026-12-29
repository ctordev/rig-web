// Command llm-hub runs the local LLM hub. Batch 0 ships a minimal
// entry point so the module builds; batch 3A replaces it with the
// full wiring.
package main

import (
	"fmt"
	"os"
)

func main() {
	fmt.Fprintln(os.Stderr, "llm-hub: skeleton build (batch 0); full wiring lands in batch 3A")
	os.Exit(1)
}
