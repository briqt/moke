import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.net.*;
import java.nio.file.Path;

/** Warm both class loaders, then alternate the order of each timed pair. */
public class Pairs {
    public static void main(String[] args) throws Exception {
        ThreadMXBean bean = (ThreadMXBean)ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        Runnable[] suites = new Runnable[2];
        int count = 0;
        for (int i = 0; i < 2; i++) {
            URL[] urls = {Path.of(args[i+1]).toUri().toURL()};
            var loader = new URLClassLoader(urls,ClassLoader.getPlatformClassLoader());
            Class<?> type = loader.loadClass("Frames");
            suites[i] = (Runnable)type.getMethod("load",String.class).invoke(null,args[0]);
            count = (int)type.getMethod("size").invoke(suites[i]);
        }
        for (int i=0; i<200; i++) { suites[0].run(); suites[1].run(); }
        int batches = 200;
        System.out.println("round side frames ns/frame bytes/frame");
        for (int pair=0; pair<5; pair++) {
            for (int i=0; i<2; i++) {
                int k = (pair+i)%2;
                long mem = bean.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                for (int j=0; j<batches; j++) suites[k].run();
                long elapsed = System.nanoTime()-start;
                long bytes = bean.getCurrentThreadAllocatedBytes()-mem;
                int n = batches*count;
                System.out.printf("%d %s %d %.1f %.2f%n",pair+1,k==0?"before":"after",n,elapsed/(double)n,bytes/(double)n);
            }
        }
        long first = (long)suites[0].getClass().getMethod("checksum").invoke(suites[0]);
        long second = (long)suites[1].getClass().getMethod("checksum").invoke(suites[1]);
        if (first != second) throw new AssertionError("Timed draw checksums differ");
        System.out.println("Timed draw checksum " + first);
    }
}
