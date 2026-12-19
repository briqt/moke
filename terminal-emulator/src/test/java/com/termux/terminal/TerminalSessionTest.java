package com.termux.terminal;

import junit.framework.TestCase;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

public class TerminalSessionTest extends TestCase {

    public void testATransportThatThrowsOnStartEndsTheSessionOnce() {
        AtomicInteger closes = new AtomicInteger();
        TerminalTransport transport = new TerminalTransport() {
            @Override public void start(TerminalSession session, int columns, int rows, int width, int height) {
                throw new IllegalStateException("refused");
            }
            @Override public void write(byte[] data, int offset, int count) { fail("No input after the end"); }
            @Override public void updateSize(int columns, int rows, int width, int height) {}
            @Override public void close() { closes.incrementAndGet(); }
        };
        List<String> calls = new CopyOnWriteArrayList<>();
        TerminalSessionClient client = recording(TerminalSessionClient.class, calls);
        TerminalSession session = new TerminalSession(transport, 200, client,
            (events, columns, rows, width, height, transcript, owner) -> recording(TerminalEngine.class, null));

        session.updateSize(80, 24, 8, 16);
        session.writeCharacter('a', false, false, false);

        assertFalse(session.isRunning());
        assertEquals(-1, session.getExitStatus());
        assertEquals(1, closes.get());
        assertEquals(1, calls.stream().filter("onEngineFailure"::equals).count());
        assertEquals(1, calls.stream().filter("onSessionFinished"::equals).count());
    }

    /** An implementation that answers defaults and records the names of the calls it gets. */
    @SuppressWarnings("unchecked")
    private static <T> T recording(Class<T> type, List<String> calls) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            if (calls != null) calls.add(method.getName());
            Class<?> result = method.getReturnType();
            if (result == boolean.class) return false;
            if (result == int.class) return 0;
            if (result == long.class) return 0L;
            if (result == float.class) return 0f;
            if (result == double.class) return 0d;
            return null;
        });
    }
}
