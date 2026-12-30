# RabbitMQ 发布确认与 return 回调

RabbitMQ 的 publisher confirm 确认消息是否到达交换机，Broker 通过 ACK 或 NACK 回调告诉生产者结果。消息发送时设置 mandatory 和 return 回调，可以收到消息到达交换机但无法路由到队列的退回通知。confirm 处理的是消息是否被 Broker 接收，return 处理的是路由不可达，两者关注点不同。生产者可以等待两者并结合超时，超时消息可能已经成功也可能没有，需要幂等消费和对账。