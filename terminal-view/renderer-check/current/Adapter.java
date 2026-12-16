import android.graphics.Canvas;
import com.termux.terminal.*;
import com.termux.view.*;

final class Adapter {
    final TerminalEngine engine;
    TerminalSearchHighlight search;
    Adapter(TerminalOutput output, int cols, int rows) {
        engine = LegacyEngine.FACTORY.create(output, cols, rows, 8, 16, 2000, null);
    }
    void search(String query) {
        search = new TerminalSearchHighlight(engine.search(query), 0);
    }
    void draw(TerminalRenderer renderer, Canvas canvas, Frames.Frame f) {
        DrawSource source = engine.frame(1, f.top, f.fraction, f.first, f.last, f.start, f.end, null, f.spans, search);
        engine.publishFrame(source);
        renderer.render(source, canvas);
    }
}
