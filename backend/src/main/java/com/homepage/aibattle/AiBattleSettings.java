package com.homepage.aibattle;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * AI 对战的运行参数。
 *
 * <p>集中在一处，方便线上不改代码就能调参（堆上限、单步预算、直播节奏）。
 * 默认值按实测：基准脚本单步约 34ms，200ms 预算有 5 倍余量；
 * 64MB 堆足够一般搜索型 AI，实测单进程常驻约 100MB。
 */
@Component
public class AiBattleSettings {

    /**
     * 子进程 classpath（runner jar 路径）。
     *
     * <p>必须显式配置：主应用是 Spring Boot fat jar，类在 BOOT-INF/classes 下，
     * 用 {@code -cp 主jar} 是启动不了 MatchRunner 的。
     */
    @Value("${aibattle.runner-classpath:}")
    public String runnerClasspath;

    /**
     * 降权用户。非空时子进程通过 runuser 以该用户运行。
     * 部署要求 runner jar 与脚本临时目录对该用户可读。
     */
    @Value("${aibattle.sandbox-user:}")
    public String sandboxUser;

    /** 每个子进程堆上限（MB） */
    @Value("${aibattle.heap-mb:64}")
    public int heapMb;

    /** 单步思考预算（毫秒） */
    @Value("${aibattle.budget-ms:200}")
    public long budgetMs;

    /** 直播节奏：每步之间的展示延迟（毫秒） */
    @Value("${aibattle.step-delay-ms:300}")
    public long stepDelayMs;

    /** 构造编排器配置 */
    public MatchOrchestrator.Config toConfig() {
        MatchOrchestrator.Config c = new MatchOrchestrator.Config();
        c.budgetMs = budgetMs;
        c.heapMb = heapMb;
        c.runnerClasspath = runnerClasspath;
        c.sandboxUser = sandboxUser;
        return c;
    }
}
