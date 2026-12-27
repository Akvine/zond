package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class RabbitDeliveriesExamples {
    private RabbitDeliveriesExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(910, """
                        import com.rabbitmq.client.Channel;
                        import org.springframework.amqp.rabbit.annotation.RabbitListener;
                        class Handler {
                            @RabbitListener(queues = "events", ackMode = "MANUAL")
                            public void receive(Channel channel, long tag, boolean redelivered) throws Exception {
                                channel.basicNack(tag, false, true);
                            }
                        }
                        """,
                        "false, true", "false, !redelivered"),
                change(911, """
                        import com.rabbitmq.client.Channel;
                        import org.springframework.amqp.rabbit.annotation.RabbitListener;
                        class Handler {
                            @RabbitListener(queues = "events", ackMode = "MANUAL")
                            public void receive(Channel channel, long tag, boolean redelivered) throws Exception {
                                if (redelivered) {
                                    channel.basicReject(tag, false);
                                }
                                channel.basicAck(tag, false);
                            }
                        }
                        """,
                        "channel.basicReject(tag, false);",
                        """
                        channel.basicReject(tag, false);
                                    return;
                        """),
                change(912, """
                        import com.rabbitmq.client.Channel;
                        import org.springframework.amqp.rabbit.annotation.RabbitListener;
                        class Handler {
                            @RabbitListener(queues = "events", ackMode = "MANUAL")
                            public void receive(Channel channel, long tag, boolean redelivered) throws Exception {
                                Channel response = channel.getConnection().createChannel();
                                response.basicAck(tag, false);
                            }
                        }
                        """,
                        "channel.getConnection().createChannel()", "channel"),
                change(913, """
                        import com.rabbitmq.client.Channel;
                        import org.springframework.amqp.rabbit.annotation.RabbitListener;
                        class Handler {
                            @RabbitListener(queues = "events", ackMode = "AUTO")
                            public void receive(Channel channel, long tag, boolean redelivered) throws Exception {
                                channel.basicAck(tag, false);
                            }
                        }
                        """,
                        "\"AUTO\"", "\"MANUAL\""));
    }
}
