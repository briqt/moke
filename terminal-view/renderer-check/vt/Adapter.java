import android.graphics.Canvas;
import com.briqt.moke.terminal.VtEngine;
import com.briqt.moke.terminal.TerminalGlyphs;
import com.termux.terminal.*;
import com.termux.view.*;

final class Adapter {
    final TerminalEngine engine;
    private final TerminalGlyphs painter = new TerminalGlyphs();

    Adapter(TerminalOutput output, int cols, int rows) {
        engine = VtEngine.open(output, cols, rows, 8, 16, 2000, null);
        engine.transportStarted();
        engine.viewport(1, 0, 0);
    }

    void search(String query) {
        TerminalEngine.Search result;
        do { result = engine.search(query); } while (!result.complete());
        // The comparison adapter focuses the first match, not the initial UI focus.
        if (result.count() > 1) {
            if (result.step(true, 0) != 0) throw new AssertionError("Search focus mismatch");
        }
    }

    void draw(TerminalRenderer renderer, Canvas canvas, Frames.Frame f) {
        DrawSource source = engine.frame(1, f.top, f.fraction, f.first, f.last, f.start, f.end, null, f.spans);
        if (source == null) throw new AssertionError("No frame for " + f.name);
        engine.publishFrame(source);
        renderer.render(source, canvas, painter);
    }
}
