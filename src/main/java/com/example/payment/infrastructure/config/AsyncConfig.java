package com.example.payment.infrastructure.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
@EnableAsync
@EnableScheduling
public class AsyncConfig {

    /**
     * Write Buffer 전용 스레드 풀
     */
    @Bean("writeBufferExecutor")
    public Executor writeBufferExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(1000);
        executor.setThreadNamePrefix("WriteBuffer-");
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * 결과를 모르는 Redis 선점을 되돌리는 전용 스레드 풀.
     *
     * 반환에 실패하면 동기화 작업을 새 트랜잭션으로 기록한다. 요청 스레드는 트랜잭션 콜백이 끝날 때까지
     * 첫 DB 연결을 놓지 못하므로, 거기서 기록하면 Redis 장애 때 몰린 요청이 연결을 하나씩 쥔 채
     * 두 번째 연결을 기다리다 모두 실패한다. 종료할 때는 남은 반환을 마칠 때까지 기다린다.
     */
    @Bean("inventoryReleaseExecutor")
    public Executor inventoryReleaseExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(8);
        executor.setThreadNamePrefix("InventoryRelease-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
