package main

import (
	"fmt"
	"os"

	"agentcontext"
)

func main() {
	var summ agentcontext.Summarizer = agentcontext.DeterministicSummarizer{}
	if os.Getenv("ENABLE_LLM_SUMMARIZER") == "1" && os.Getenv("OPENAI_API_KEY") != "" {
		summ = agentcontext.NewOpenAICompatibleSummarizerFromEnv()
	}
	srv := agentcontext.NewMcpServer(agentcontext.NewMemoryStore(summ, agentcontext.DefaultMaxActiveRefs))
	if err := srv.ServeStdio(os.Stdin, os.Stdout); err != nil {
		fmt.Fprintf(os.Stderr, "stdio server error: %v\n", err)
		os.Exit(1)
	}
}
