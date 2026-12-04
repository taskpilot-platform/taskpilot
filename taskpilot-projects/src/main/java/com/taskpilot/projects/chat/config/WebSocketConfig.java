package com.taskpilot.projects.chat.config;

import com.taskpilot.infrastructure.config.security.CorsOriginProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final StompAuthChannelInterceptor stompAuthChannelInterceptor;
    private final CorsOriginProperties corsOriginProperties;
    private final StompOutboundAuthorizationInterceptor stompOutboundAuthorizationInterceptor;
    private final StompWebSocketSessionTracker stompWebSocketSessionTracker;

    @Autowired
    public WebSocketConfig(
            StompAuthChannelInterceptor stompAuthChannelInterceptor,
            CorsOriginProperties corsOriginProperties,
            StompOutboundAuthorizationInterceptor stompOutboundAuthorizationInterceptor,
            StompWebSocketSessionTracker stompWebSocketSessionTracker
    ) {
        this.stompAuthChannelInterceptor = stompAuthChannelInterceptor;
        this.corsOriginProperties = corsOriginProperties;
        this.stompOutboundAuthorizationInterceptor = stompOutboundAuthorizationInterceptor;
        this.stompWebSocketSessionTracker = stompWebSocketSessionTracker;
    }

    public WebSocketConfig(
            StompAuthChannelInterceptor stompAuthChannelInterceptor,
            CorsOriginProperties corsOriginProperties
    ) {
        this(stompAuthChannelInterceptor, corsOriginProperties, null, null);
    }

    @Bean(name = "stompBrokerTaskScheduler")
    public TaskScheduler stompBrokerTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("stomp-heartbeat-");
        scheduler.initialize();
        return scheduler;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        config.enableSimpleBroker("/topic")
                .setTaskScheduler(stompBrokerTaskScheduler())
                .setHeartbeatValue(new long[]{10_000L, 10_000L});
        config.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        String[] allowedOrigins = corsOriginProperties.getAllowedOriginsArray();
        registry.addEndpoint("/ws/chat")
                .setAllowedOrigins(allowedOrigins)
                .withSockJS();

        registry.addEndpoint("/ws/chat")
                .setAllowedOrigins(allowedOrigins);
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(stompAuthChannelInterceptor);
    }

    @Override
    public void configureClientOutboundChannel(ChannelRegistration registration) {
        if (stompOutboundAuthorizationInterceptor != null) {
            registration.interceptors(stompOutboundAuthorizationInterceptor);
        }
    }

    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registry) {
        if (stompWebSocketSessionTracker != null) {
            registry.addDecoratorFactory(stompWebSocketSessionTracker.decoratorFactory());
        }
    }
}
