package me.mzj.baton;

import me.mzj.baton.ai.AiProviderRegistry;
import me.mzj.baton.ai.provider.AntigravityLsProvider;
import me.mzj.baton.ai.provider.AntigravitySdkProvider;
import me.mzj.baton.ai.provider.CliAgentProvider;
import me.mzj.baton.ai.provider.OpenAiCompatibleProvider;
import me.mzj.baton.ai.provider.SimulatedProvider;
import me.mzj.baton.engine.OrchestrationEngine;
import me.mzj.baton.http.BatonHttpServer;
import me.mzj.baton.store.FileTaskStore;

import java.nio.file.Path;

/**
 * Baton 本地人机协作编排服务主程序入口（唯一依赖组装根 Composition Root）。
 */
public final class BatonApp {

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8088"));
        Path baseDir = Path.of(".").toAbsolutePath().normalize();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> {
                    if (i + 1 < args.length) port = Integer.parseInt(args[++i]);
                }
                case "--host" -> {
                    if (i + 1 < args.length) host = args[++i];
                }
                case "--base-dir" -> {
                    if (i + 1 < args.length) baseDir = Path.of(args[++i]).toAbsolutePath().normalize();
                }
                default -> {
                }
            }
        }

        FileTaskStore store = new FileTaskStore(baseDir);
        AiProviderRegistry registry = createDefaultRegistry(baseDir, store, 600L);
        OrchestrationEngine engine = new OrchestrationEngine(store, registry::resolveActiveProvider, 1200L);
        BatonHttpServer server = new BatonHttpServer(host, port, baseDir, store, registry, engine);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            engine.close();
        }));

        server.start();
        int actualPort = server.getPort();
        System.out.println("============================================================");
        System.out.println("  Baton · 人机协作编排服务 已启动");
        System.out.println("  Web 交互控制台   : http://" + host + ":" + actualPort);
        System.out.println("  健康检查与状态   : http://" + host + ":" + actualPort + "/api/health");
        System.out.println("  当前 AI 提供方   : " + registry.resolveActiveProvider().displayName());
        System.out.println("  数据与产物目录   : " + baseDir.resolve("data"));
        System.out.println("============================================================");
    }

    public static AiProviderRegistry createDefaultRegistry(Path baseDir, FileTaskStore store, long simulatedDelayMs) {
        return new AiProviderRegistry(store)
                .register(new OpenAiCompatibleProvider())
                .register(new CliAgentProvider())
                .register(new AntigravityLsProvider())
                .register(new AntigravitySdkProvider(baseDir))
                .register(new SimulatedProvider(simulatedDelayMs));
    }
}
