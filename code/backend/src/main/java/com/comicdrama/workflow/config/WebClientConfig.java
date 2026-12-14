

package com.comicdrama.workflow.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.transport.logging.AdvancedByteBufFormat;
import java.time.Duration;

@Configuration
public class WebClientConfig {

    @Bean
    public WebClient webClient() {
        HttpClient httpClient = HttpClient.create()
                .resolver(io.netty.resolver.DefaultAddressResolverGroup.INSTANCE)
                // 12-14 实测：14 镜分镜（max_tokens=16000）模型耗时 131s，3 分钟超时不够 → 放宽到 10 分钟
                .responseTimeout(Duration.ofMinutes(10))
                .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, 60000)
                .wiretap("reactor.netty.http.client.HttpClient",
                        io.netty.handler.logging.LogLevel.DEBUG, AdvancedByteBufFormat.TEXTUAL);

        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .defaultHeader("Accept", "application/json")
                .defaultHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                // 增大内存缓冲区至 50MB，默认 256KB 会导致下载参考图时 DataBufferLimitException
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(50 * 1024 * 1024))
                .filter((request, next) -> {
                    System.out.println("=== WebClient Request ===");
                    System.out.println("URI: " + request.url());
                    System.out.println("Method: " + request.method());
                    request.headers().forEach((k, v) -> System.out.println("Header: " + k + " = " + v));
                    return next.exchange(request)
                            .doOnNext(response -> {
                                System.out.println("=== WebClient Response ===");
                                System.out.println("Status: " + response.statusCode());
                            })
                            .doOnError(err -> System.out.println("=== WebClient Error: " + err.getMessage()));
                })
                .build();
    }
}
