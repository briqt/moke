import android.graphics.Canvas;
import com.briqt.moke.core.uniffi.VtFrameRequest;
import com.briqt.moke.terminal.TerminalGlyphs;
import com.briqt.moke.terminal.VtFrame;
import com.briqt.moke.terminal.VtFrameReader;
import com.termux.view.TerminalRenderer;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Draws a frame the engine's frame example wrote: its parts, each after a little-endian length. */
final class Adapter {
    private final TerminalGlyphs painter = new TerminalGlyphs();

    void draw(TerminalRenderer renderer, Canvas canvas, Path file, int top, int fraction, boolean phase)
            throws IOException, ReflectiveOperationException {
        ByteBuffer data = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        List<byte[]> parts = new ArrayList<>();
        while (data.hasRemaining()) {
            byte[] part = new byte[data.getInt()];
            data.get(part);
            parts.add(part);
        }
        int[] next = {0};
        VtFrame frame = new VtFrameReader().read(request(top, fraction), null, q -> parts.get(next[0]++));
        if (next[0] != parts.size()) throw new AssertionError("Unread parts in " + file);
        frame.setPhase(phase);
        renderer.render(frame, canvas, painter);
    }

    /** The request the example answered: its session, binding 1 and window 1. */
    private static VtFrameRequest request(int top, int fraction) throws ReflectiveOperationException {
        for (Constructor<?> c : VtFrameRequest.class.getDeclaredConstructors()) {
            if (c.getParameterCount() != 8) continue;
            c.setAccessible(true);
            return (VtFrameRequest) c.newInstance("frames", 1L, 1L, top, (short) fraction, 0L, 0L, 0);
        }
        throw new NoSuchMethodException("VtFrameRequest");
    }
}
