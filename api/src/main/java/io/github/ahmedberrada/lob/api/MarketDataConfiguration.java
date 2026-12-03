package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.marketdata.MarketDataPublisher;
import io.github.ahmedberrada.lob.marketdata.transparency.TradePublications;
import io.github.ahmedberrada.lob.marketdata.transparency.TransparencyPolicy;
import io.github.ahmedberrada.lob.service.MatchingService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import tools.jackson.databind.json.JsonMapper;

/** Publishes the order books over WebSocket (ADR-0007), and keeps the trades' publications (ADR-0029). */
@Configuration(proxyBeanMethods = false)
@EnableWebSocket
class MarketDataConfiguration implements WebSocketConfigurer {

    private final MarketDataWebSocketHandler handler;

    MarketDataConfiguration(MatchingService service, MarketDataPublisher publisher, JsonMapper json,
            LobProperties properties) {
        this.handler = new MarketDataWebSocketHandler(service, publisher, json, properties.marketData().queueCapacity());
    }

    /** The level-2 feeds: a large-in-scale trade is left out of them, and published when due (TT-006). */
    @Bean
    static MarketDataPublisher marketDataPublisher(MatchingService service, TransparencyPolicy policy) {
        return MarketDataPublisher.start(service, policy);
    }

    /** Every trade's publication, rebuilt from the journals at start (TT-007). */
    @Bean
    static TradePublications tradePublications(MatchingService service, TransparencyPolicy policy,
            LobProperties properties) {
        return TradePublications.start(service, properties.dataDirectory(), policy);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, MarketDataWebSocketHandler.PATH + "*").addInterceptors(handler);
    }
}
