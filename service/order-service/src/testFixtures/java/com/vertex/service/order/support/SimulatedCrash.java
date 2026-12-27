package com.vertex.service.order.support;

/** 模拟进程在某一步中断。是 Error，业务代码里的 catch (Exception) 接不住 */
public class SimulatedCrash extends Error {
    public SimulatedCrash(String where) {
        super("simulated crash: " + where);
    }
}
