package ru.it_spectrum.ai.loki.mcp.config;

import io.modelcontextprotocol.server.McpServer;
import org.springframework.ai.mcp.customizer.McpServerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class McpServerConfig {

    /**
     * Keeps tool calls serialized on the stdio reader thread.
     */
    @Bean
    McpServerCustomizer<McpServer.SyncSpecification<?>> immediateStdioExecution() {
        return builder -> builder.immediateExecution(true);
    }
}
