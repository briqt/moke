import android.graphics.Canvas;
import com.termux.terminal.*;
import com.termux.view.*;

final class Adapter {
    final TerminalEmulator engine;
    TerminalSearchHighlight search;
    Adapter(TerminalOutput output, int cols, int rows) {
        engine = new TerminalEmulator(output, cols, rows, 8, 16, 2000, null);
    }
    void search(String query) {
        search = new TerminalSearchHighlight(TerminalBufferSearch.search(engine.getScreen(), query), 0);
    }
    void draw(TerminalRenderer renderer, Canvas canvas, Frames.Frame f) {
        renderer.render(engine, canvas, f.top, f.fraction, f.first, f.last, f.start, f.end, f.spans, search);
    }
}
