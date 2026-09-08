package com.bupt.aidigest.aspect;

import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/**
 * M6 预演：用 AOP 给所有接口加"耗时监控 + 异常记录"。
 *
 * <p>比喻：公司前台的**登记本**。每个部门（接口）本来各干各的，
 * 老板想统一知道"谁接待了客人、花了多久、有没有出岔子"——
 * 总不能去每个部门的方法里都写一遍计时代码（那是侵入式、改 100 处）。
 * 于是在大门（切面）放一本登记本，所有人进出自动记一笔。
 * 这个"统一加在门口、不改动部门内部代码"的东西，就叫 AOP。
 *
 * <p>三个面试必背点，全在这 20 行里：
 *   ① {@code pjp.proceed()} = 放行，让原方法真的执行。
 *      **不写这行，原方法根本不会跑**——这是 AOP 最常见的低级错误。
 *   ② 必须 {@code return} proceed() 的结果。
 *      不 return，调用方拿到的是 null（接口返回空），且不报错，极难排查。
 *   ③ catch 里必须 {@code throw ex} 把异常原样抛出去。
 *      吞掉异常 = 上层以为一切正常 —— 这跟事务失效的"异常被吞"是同一个坑。
 *
 * <p>切点表达式 {@code execution(* com.bupt.aidigest.web..*(..))} 拆开读：
 *   - {@code execution(}          ：在方法执行时切入
 *   - {@code *}                   ：返回值任意
 *   - {@code com.bupt.aidigest.web..*} ：web 包及其子包下的任意类
 *   - {@code *}                   ：任意方法名
 *   - {@code (..)}                ：参数任意
 */
@Slf4j
@Aspect
@Component
public class AccessLogAspect {

    /** 只打一次：把"代理类"和"真身类"的名字暴露出来，用来验证 Spring 到底用了哪种代理。 */
    private static final java.util.concurrent.atomic.AtomicBoolean FIRST = new java.util.concurrent.atomic.AtomicBoolean(true);

    @Around("execution(* com.bupt.aidigest.web..*(..))")
    public Object logAround(ProceedingJoinPoint pjp) throws Throwable {
        if (FIRST.compareAndSet(true, false)) {
            log.info("[aop] 代理类 = {}", pjp.getThis().getClass().getName());
            log.info("[aop] 真身类 = {}", pjp.getTarget().getClass().getName());
        }
        long start = System.currentTimeMillis();
        String method = pjp.getSignature().toShortString();
        try {
            Object result = pjp.proceed();
            log.info("[aop] {} 耗时 {}ms 正常返回", method, System.currentTimeMillis() - start);
            return result;
        } catch (Throwable ex) {
            log.warn("[aop] {} 耗时 {}ms 抛异常：{}", method,
                    System.currentTimeMillis() - start, ex.toString());
            throw ex;
        }
    }
}
