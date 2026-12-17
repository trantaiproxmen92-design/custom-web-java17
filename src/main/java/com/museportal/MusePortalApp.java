package com.museportal;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executors;

/**
 * Diem khoi chay chinh cua ung dung Web Java 17 ket hop loi Python muse2api.
 */
public final class MusePortalApp {
    public static void main(String[] args) throws IOException {
        PortalConfig config = PortalConfig.load();
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .executor(Executors.newCachedThreadPool())
                .build();

        PythonCoreManager pythonCore = new PythonCoreManager(config, httpClient);
        ProxyShieldService proxyShield = new ProxyShieldService();
        BrowserLauncherService browserLauncher = new BrowserLauncherService(config, httpClient);
        browserLauncher.setProxyShieldService(proxyShield);
        CharacterVaultService characterVault = new CharacterVaultService();
        ScriptStudioService scriptStudio = new ScriptStudioService(config, httpClient, characterVault);
        SkillKnowledgeService skillKnowledge = new SkillKnowledgeService();
        WorkspaceStateService workspaceState = new WorkspaceStateService();
        BatchStudioService batchStudio = new BatchStudioService(config, httpClient, characterVault, scriptStudio);
        AccountProxyRuntimeService runtimeService = new AccountProxyRuntimeService(config, httpClient);
        MuseApiProxy apiProxy = new MuseApiProxy(
                config, httpClient, pythonCore, browserLauncher,
                characterVault, scriptStudio, skillKnowledge, workspaceState, batchStudio, runtimeService, proxyShield);
        StaticAssetHandler staticHandler = new StaticAssetHandler();

        HttpServer server = HttpServer.create(new InetSocketAddress(config.getHost(), config.getPort()), 128);
        server.setExecutor(Executors.newCachedThreadPool());

        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/api/")
                    || path.startsWith("/v1/media/")
                    || path.startsWith("/media/")
                    || path.startsWith("/v1/voice-previews/")
                    || path.startsWith("/voice-previews/")
                    || path.startsWith("/character-images/")
                    || path.startsWith("/merged/")
                    || path.startsWith("/batch-uploads/")
                    || path.startsWith("/affiliate-media/")
                    || path.startsWith("/comic-media/")
                    || path.startsWith("/google-media/")) {
                apiProxy.handle(exchange);
            } else {
                staticHandler.handle(exchange);
            }
        });

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("[MusePortal] Dang tat may chu Java 17 va don dep...");
            server.stop(1);
            browserLauncher.shutdown();
            proxyShield.shutdown();
            pythonCore.stop();
        }, "shutdown-hook"));

        server.start();

        String portalUrl = "http://" + config.getHost() + ":" + config.getPort();
        System.out.println("============================================================");
        System.out.println("  MusePortal Java 17 Web da khoi dong!");
        System.out.println("  Giao dien Web : " + portalUrl);
        System.out.println("  Loi Python    : " + config.getPythonBaseUrl());
        System.out.println("  Repo muse2api : " + config.getMuseRepoPath());
        System.out.println("============================================================");

        if (config.isAutoStartPython()) {
            Thread starter = new Thread(() -> {
                var res = pythonCore.start();
                System.out.println("[MusePortal] Tu dong kiem tra loi Python: " + res.get("message"));
            }, "python-auto-starter");
            starter.setDaemon(true);
            starter.start();
        }
    }
}
