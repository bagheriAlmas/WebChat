package io.github.bagherialmas.webchat.presence;

import io.github.bagherialmas.webchat.auth.AuthenticationService;
import io.github.bagherialmas.webchat.auth.SocketTickets;
import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.common.RateLimits;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.messaging.SessionConnectedEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Configuration(proxyBeanMethods = false)
@EnableWebSocketMessageBroker
@EnableScheduling
class WebSocketConfiguration implements WebSocketMessageBrokerConfigurer {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(WebSocketConfiguration.class);
    private static final Set<String> COMMANDS = Set.of("/app/chat.send", "/app/chat.delivered", "/app/chat.read",
            "/app/chat.typing", "/app/chat.edit", "/app/chat.delete");
    private static final Set<String> QUEUES = Set.of("/user/queue/messages", "/user/queue/message-status",
            "/user/queue/presence", "/user/queue/typing", "/user/queue/message-events", "/user/queue/errors");

    private final PresenceRegistry presence;
    private final JwtDecoder decoder;
    private final AuthenticationService auth;
    private final RateLimits limits;
    private final SocketTickets tickets;
    private final ThreadPoolTaskScheduler heartbeat;
    private final String[] origins;
    private final io.micrometer.core.instrument.MeterRegistry metrics;
    private final long interval;

    WebSocketConfiguration(PresenceRegistry presence, JwtDecoder decoder, AuthenticationService auth, RateLimits limits, SocketTickets tickets,
                           @Lazy @Qualifier("chatHeartbeat") ThreadPoolTaskScheduler chatHeartbeat,
                           @Value("${webchat.websocket.origins:http://localhost:8080,http://127.0.0.1:8080}") String origins,
                           @Value("${webchat.websocket.heartbeat-ms:10000}") long interval,
                           @Value("${webchat.production:false}") boolean production, io.micrometer.core.instrument.MeterRegistry metrics) {
        this.presence = presence;
        this.decoder = decoder;
        this.auth = auth;
        this.limits = limits;
        this.tickets = tickets;
        this.heartbeat = chatHeartbeat;
        this.interval = interval;
        this.metrics = metrics;
        this.origins = java.util.Arrays.stream(origins.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toArray(String[]::new);
        if (this.origins.length == 0 || java.util.Arrays.stream(this.origins)
                .anyMatch(origin -> origin.contains("*") || (production && !origin.startsWith("https://")))) {
            throw new IllegalArgumentException("Configure explicit WebSocket origins");
        }
    }

    @Bean
    @org.springframework.context.annotation.Primary
    static ThreadPoolTaskScheduler chatHeartbeat() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("chat-heartbeat-");
        return scheduler;
    }

    @Override public void registerStompEndpoints(StompEndpointRegistry endpoints) {
        endpoints.setPreserveReceiveOrder(true);
        endpoints.setErrorHandler(new org.springframework.web.socket.messaging.StompSubProtocolErrorHandler() {
            @Override
            public Message<byte[]> handleClientMessageProcessingError(Message<byte[]> message, Throwable failure) {
                var response = StompHeaderAccessor.create(StompCommand.ERROR);
                response.setMessage("STOMP_REQUEST_REJECTED");
                response.setLeaveMutable(true);
                return org.springframework.messaging.support.MessageBuilder.createMessage(new byte[0], response.getMessageHeaders());
            }
        });
        endpoints.addEndpoint("/ws").setAllowedOrigins(origins).addInterceptors(new HandshakeInterceptor() {
            @Override public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                                     WebSocketHandler handler, Map<String, Object> attributes) {
                attributes.put("chat.browser", request.getHeaders().getOrigin() != null);
                return true;
            }

            @Override public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                                 WebSocketHandler handler, Exception failure) {}
        });
    }

    @Override public void configureMessageBroker(MessageBrokerRegistry broker) {
        broker.setApplicationDestinationPrefixes("/app");
        broker.setUserDestinationPrefix("/user");
        broker.enableSimpleBroker("/queue").setTaskScheduler(heartbeat).setHeartbeatValue(new long[]{interval, interval});
        broker.setPreservePublishOrder(true);
    }

    @Override public void configureWebSocketTransport(WebSocketTransportRegistration transport) {
        transport.setMessageSizeLimit(32768).setSendBufferSizeLimit(262144).setSendTimeLimit(10000)
                .setTimeToFirstMessage(10000)
                .addDecoratorFactory(handler -> new WebSocketHandlerDecorator(handler) {
                    @Override public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                        if (presence.transport(session)) super.afterConnectionEstablished(session);
                        else session.close(CloseStatus.POLICY_VIOLATION);
                    }
                    @Override public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) throws Exception {
                        presence.activity(session.getId());
                        super.handleMessage(session, message);
                    }
                    @Override public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                        try {
                            super.afterConnectionClosed(session, status);
                        } finally {
                            presence.disconnect(session.getId());
                        }
                    }
                });
    }

    @Override public void configureClientInboundChannel(ChannelRegistration channel) {
        channel.taskExecutor().corePoolSize(4).maxPoolSize(12).queueCapacity(256);
        channel.interceptors(new ChannelInterceptor() {
            @Override public Message<?> preSend(Message<?> message, MessageChannel target) {
                var headers = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
                if (headers == null || headers.getCommand() == null) return message;
                try {
                    return authorize(message, headers);
                } catch (ApiFailure failure) {
                    metrics.counter("chat.websocket.rejections", "code", failure.code()).increment();
                    LOG.debug("stomp_rejected connectionId={} command={} code={}",
                            headers.getSessionId(), headers.getCommand(), failure.code());
                    presence.reject(headers.getSessionId());
                    return null;
                }
            }

            private Message<?> authorize(Message<?> message, StompHeaderAccessor headers) {
                StompCommand command = headers.getCommand();
                if (command == StompCommand.CONNECT || command == StompCommand.STOMP) {
                    authenticate(headers);
                    return message;
                }
                if (command == StompCommand.DISCONNECT) return message;
                if (!(headers.getUser() instanceof JwtAuthenticationToken authenticated) || !auth.active(authenticated.getToken())) {
                    throw ApiFailure.unauthorized();
                }
                String destination = headers.getDestination();
                if (command == StompCommand.SEND && destination != null && COMMANDS.contains(destination)) return message;
                if (command == StompCommand.SUBSCRIBE && destination != null && QUEUES.contains(destination)) {
                    limits.check("subscriptions:" + headers.getSessionId(), 24, 60);
                    var attributes = headers.getSessionAttributes();
                    String id = headers.getSubscriptionId();
                    if (attributes == null || id == null || id.length() > 64
                            || attributes.putIfAbsent("subscription:" + destination, id) != null) {
                        throw ApiFailure.forbidden("SUBSCRIPTION_LIMIT");
                    }
                    return message;
                }
                if (command == StompCommand.UNSUBSCRIBE) {
                    var attributes = headers.getSessionAttributes();
                    if (attributes != null && headers.getSubscriptionId() != null) {
                        for (String queue : QUEUES) {
                            attributes.remove("subscription:" + queue, headers.getSubscriptionId());
                        }
                    }
                    return message;
                }
                throw ApiFailure.forbidden("DESTINATION_NOT_ALLOWED");
            }
        });
    }

    @Override public void configureClientOutboundChannel(ChannelRegistration channel) {
        channel.taskExecutor().corePoolSize(4).maxPoolSize(12).queueCapacity(256);
        channel.interceptors(new ChannelInterceptor() {
            @Override public Message<?> preSend(Message<?> message, MessageChannel target) {
                var headers = message.getHeaders();
                if (SimpMessageHeaderAccessor.getMessageType(headers) == SimpMessageType.MESSAGE
                        && !presence.canReceive(SimpMessageHeaderAccessor.getSessionId(headers))) return null;
                return message;
            }
        });
    }

    private void authenticate(StompHeaderAccessor headers) {
        Jwt token;
        String bearer = headers.getFirstNativeHeader("Authorization");
        String actual = headers.getFirstNativeHeader("X-XSRF-TOKEN");
        headers.removeNativeHeader("Authorization");
        headers.removeNativeHeader("X-XSRF-TOKEN");
        Map<String, Object> attributes = headers.getSessionAttributes();
        if (attributes == null || attributes.putIfAbsent("chat.connect", true) != null) throw ApiFailure.unauthorized();
        if (Boolean.TRUE.equals(attributes.get("chat.browser")) || bearer == null) {
            if (!(headers.getUser() instanceof JwtAuthenticationToken principal)
                    || !tickets.consume(actual, principal.getToken())) {
                throw ApiFailure.unauthorized();
            }
            token = principal.getToken();
        } else {
            if (!bearer.startsWith("Bearer ")) throw ApiFailure.unauthorized();
            try {
                token = decoder.decode(bearer.substring(7));
            } catch (JwtException failure) {
                throw ApiFailure.unauthorized();
            }
        }
        if (!auth.active(token)) throw ApiFailure.unauthorized();
        limits.check("connections:" + token.getSubject(), 20, 60);
        headers.setUser(new JwtAuthenticationToken(token, List.of(), token.getSubject()));
    }

    @EventListener void connected(SessionConnectedEvent event) {
        if (event.getUser() instanceof JwtAuthenticationToken principal) {
            String id = StompHeaderAccessor.wrap(event.getMessage()).getSessionId();
            if (id == null) return;
            try {
                presence.activate(id, principal.getToken());
            } catch (ApiFailure failure) {
                presence.close(id, CloseStatus.POLICY_VIOLATION);
            }
        }
    }

    @EventListener void disconnected(SessionDisconnectEvent event) { presence.disconnect(event.getSessionId()); }
}
