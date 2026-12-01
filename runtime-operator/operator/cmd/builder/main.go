package main

import (
	"context"
	"log/slog"
	"os"
	"os/signal"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/builder"
)

func main() {
	log := slog.New(slog.NewTextHandler(os.Stderr, nil))
	cfg, err := builder.ConfigFromEnv()
	if err != nil {
		log.Error("config", "err", err)
		os.Exit(2)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	if err := builder.Run(ctx, cfg, log); err != nil {
		log.Error("builder failed", "err", err)
		os.Exit(1)
	}
}
