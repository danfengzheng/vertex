package com.vertex.service.order.support;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;

/** 在第 n 次数据库写入之前或之后中断；不设置时只计数并记录语句 */
@Intercepts(@Signature(type = Executor.class, method = "update",
        args = {MappedStatement.class, Object.class}))
public class CrashOnWrite implements Interceptor {

    public volatile int crashAt = -1;
    public volatile boolean after;
    /** 每次写库成功后回调（参数为语句名），用来在指定时刻插入别的操作 */
    public volatile java.util.function.Consumer<String> onWrite = s -> {};
    public final java.util.List<String> statements = new java.util.concurrent.CopyOnWriteArrayList<>();

    public void arm(int index, boolean afterWrite) {
        statements.clear();
        crashAt = index;
        after = afterWrite;
    }

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        String id = ((MappedStatement) invocation.getArgs()[0]).getId();
        int index = statements.size();
        statements.add(id.substring(id.lastIndexOf('.', id.lastIndexOf('.') - 1) + 1));
        if (index == crashAt && !after) throw new SimulatedCrash("before write " + id);
        Object result = invocation.proceed();
        onWrite.accept(statements.isEmpty() ? "" : statements.get(statements.size() - 1));
        if (index == crashAt && after) throw new SimulatedCrash("after write " + id);
        return result;
    }
}
