package com.tomato.live.dispatch.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name = "tomato.worker.enabled", havingValue = "true", matchIfMissing = true)
public class DispatchRabbitConfig {

    @Bean
    public DirectExchange dispatchExchange(
            @Value("${dispatch.exchange}") String exchange
    ) {
        return new DirectExchange(exchange, true, false);
    }

    @Bean
    public Queue dispatchQueue(
            @Value("${dispatch.queue}") String queue,
            @Value("${dispatch.dead-letter.exchange}")
            String deadLetterExchange,
            @Value("${dispatch.dead-letter.routing-key}")
            String deadLetterRoutingKey
    ) {
        return QueueBuilder.durable(queue)
                .deadLetterExchange(deadLetterExchange)
                .deadLetterRoutingKey(deadLetterRoutingKey)
                .build();
    }

    @Bean
    public Binding dispatchBinding(
            @Qualifier("dispatchQueue") Queue dispatchQueue,
            @Qualifier("dispatchExchange") DirectExchange dispatchExchange,
            @Value("${dispatch.routing-key}") String routingKey
    ) {
        return BindingBuilder
                .bind(dispatchQueue)
                .to(dispatchExchange)
                .with(routingKey);
    }

    @Bean
    public DirectExchange dispatchDeadLetterExchange(
            @Value("${dispatch.dead-letter.exchange}")
            String exchange
    ) {
        return new DirectExchange(exchange, true, false);
    }

    @Bean
    public Queue dispatchDeadLetterQueue(
            @Value("${dispatch.dead-letter.queue}")
            String queue
    ) {
        return QueueBuilder.durable(queue).build();
    }

    @Bean
    public Binding dispatchDeadLetterBinding(
            @Qualifier("dispatchDeadLetterQueue") Queue dispatchDeadLetterQueue,
            @Qualifier("dispatchDeadLetterExchange") DirectExchange dispatchDeadLetterExchange,
            @Value("${dispatch.dead-letter.routing-key}")
            String routingKey
    ) {
        return BindingBuilder
                .bind(dispatchDeadLetterQueue)
                .to(dispatchDeadLetterExchange)
                .with(routingKey);
    }
}
