// Command operator runs the Fleet and GameServer controllers and the allocation API.
package main

import (
	"context"
	"errors"
	"flag"
	"net/http"
	"os"
	"time"

	"k8s.io/apimachinery/pkg/runtime"
	utilruntime "k8s.io/apimachinery/pkg/util/runtime"
	clientgoscheme "k8s.io/client-go/kubernetes/scheme"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/cache"
	"sigs.k8s.io/controller-runtime/pkg/healthz"
	"sigs.k8s.io/controller-runtime/pkg/log/zap"
	metricsserver "sigs.k8s.io/controller-runtime/pkg/metrics/server"

	gamesv1 "github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/api/v1alpha1"
	"github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/internal/allocator"
	"github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/internal/controller"
)

func main() {
	var namespace, allocatorAddr, metricsAddr, probeAddr string
	var leaderElect bool
	flag.StringVar(&namespace, "namespace", os.Getenv("WATCH_NAMESPACE"), "namespace to manage")
	flag.StringVar(&allocatorAddr, "allocator-addr", ":8090", "allocation API listen address")
	flag.StringVar(&metricsAddr, "metrics-addr", ":8080", "Prometheus metrics listen address")
	flag.StringVar(&probeAddr, "health-addr", ":8081", "health probe listen address")
	flag.BoolVar(&leaderElect, "leader-elect", true, "run controllers on one replica at a time")
	opts := zap.Options{}
	opts.BindFlags(flag.CommandLine)
	flag.Parse()
	ctrl.SetLogger(zap.New(zap.UseFlagOptions(&opts)))
	setupLog := ctrl.Log.WithName("setup")

	if namespace == "" {
		setupLog.Error(errors.New("missing namespace"), "set --namespace or WATCH_NAMESPACE")
		os.Exit(1)
	}

	scheme := runtime.NewScheme()
	utilruntime.Must(clientgoscheme.AddToScheme(scheme))
	utilruntime.Must(gamesv1.AddToScheme(scheme))

	mgr, err := ctrl.NewManager(ctrl.GetConfigOrDie(), ctrl.Options{
		Scheme:                  scheme,
		Cache:                   cache.Options{DefaultNamespaces: map[string]cache.Config{namespace: {}}},
		Metrics:                 metricsserver.Options{BindAddress: metricsAddr},
		HealthProbeBindAddress:  probeAddr,
		LeaderElection:          leaderElect,
		LeaderElectionID:        "fleet-operator.games.tejesh.dev",
		LeaderElectionNamespace: namespace,
	})
	if err != nil {
		setupLog.Error(err, "creating manager")
		os.Exit(1)
	}

	if err := (&controller.FleetReconciler{
		Client: mgr.GetClient(), Reader: mgr.GetAPIReader(), Scheme: scheme,
	}).SetupWithManager(mgr); err != nil {
		setupLog.Error(err, "setting up fleet controller")
		os.Exit(1)
	}
	if err := (&controller.GameServerReconciler{Client: mgr.GetClient(), Scheme: scheme}).SetupWithManager(mgr); err != nil {
		setupLog.Error(err, "setting up gameserver controller")
		os.Exit(1)
	}

	alloc := &allocator.Allocator{
		Client:    mgr.GetClient(),
		Namespace: namespace,
		Notify:    allocator.HTTPNotifier(&http.Client{Timeout: 2 * time.Second}),
	}
	if err := mgr.Add(&httpServer{addr: allocatorAddr, handler: alloc.Handler()}); err != nil {
		setupLog.Error(err, "adding allocator server")
		os.Exit(1)
	}

	utilruntime.Must(mgr.AddHealthzCheck("ping", healthz.Ping))
	utilruntime.Must(mgr.AddReadyzCheck("ping", healthz.Ping))

	setupLog.Info("starting", "namespace", namespace)
	if err := mgr.Start(ctrl.SetupSignalHandler()); err != nil {
		setupLog.Error(err, "manager exited")
		os.Exit(1)
	}
}

// httpServer runs the allocation API inside the manager. It serves on every replica (allocation
// is safe to run concurrently), so it does not wait for leader election.
type httpServer struct {
	addr    string
	handler http.Handler
}

func (s *httpServer) NeedLeaderElection() bool { return false }

func (s *httpServer) Start(ctx context.Context) error {
	srv := &http.Server{Addr: s.addr, Handler: s.handler, ReadHeaderTimeout: 5 * time.Second}
	go func() {
		<-ctx.Done()
		shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdown)
	}()
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
}
