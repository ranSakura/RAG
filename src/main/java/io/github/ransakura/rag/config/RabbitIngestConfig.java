package io.github.ransakura.rag.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableRabbit
public class RabbitIngestConfig {

    public static final String INGEST_EXCHANGE = "rag.ingest.exchange";
    public static final String INGEST_QUEUE = "rag.ingest.queue";
    public static final String INGEST_ROUTING_KEY = "rag.ingest";
    public static final String INGEST_DLX = "rag.ingest.dlx.exchange";
    public static final String INGEST_DLQ = "rag.ingest.dlq";
    public static final String INGEST_DLQ_ROUTING_KEY = "rag.ingest.dead";

    @Bean
    public MessageConverter rabbitMessageConverter(ObjectMapper objectMapper) {
        return new Jackson2JsonMessageConverter(objectMapper);
    }

    @Bean
    public DirectExchange ingestExchange() {
        return new DirectExchange(INGEST_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange ingestDeadLetterExchange() {
        return new DirectExchange(INGEST_DLX, true, false);
    }

    @Bean
    public Queue ingestQueue() {
        return QueueBuilder.durable(INGEST_QUEUE)
                .deadLetterExchange(INGEST_DLX)
                .deadLetterRoutingKey(INGEST_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue ingestDeadLetterQueue() {
        return QueueBuilder.durable(INGEST_DLQ).build();
    }

    @Bean
    public Binding ingestBinding(Queue ingestQueue, DirectExchange ingestExchange) {
        return BindingBuilder.bind(ingestQueue).to(ingestExchange).with(INGEST_ROUTING_KEY);
    }

    @Bean
    public Binding ingestDeadLetterBinding(Queue ingestDeadLetterQueue,
                                           DirectExchange ingestDeadLetterExchange) {
        return BindingBuilder.bind(ingestDeadLetterQueue)
                .to(ingestDeadLetterExchange)
                .with(INGEST_DLQ_ROUTING_KEY);
    }
}
