package com.jarglass.cancel;

/** Ends this process, and what it started, when the process that started it is gone, however that one ended. */
public final class ParentWatch {
    private ParentWatch() {}

    public static void start() {
        Long pid = Long.getLong("jarglass.parent");
        if (pid == null) return;
        // the handle also knows when the process was started, so another one that gets the same number later is not mistaken for it
        ProcessHandle parent = ProcessHandle.of(pid).orElse(null);
        Thread t = new Thread(() -> {
            while (parent != null && parent.isAlive()) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            }
            killChildren();
            Runtime.getRuntime().halt(4);
        }, "parent-watch");
        t.setDaemon(true);
        t.start();
    }

    public static void killChildren() {
        ProcessHandle.current().descendants().forEach(ProcessHandle::destroyForcibly);
    }
}
