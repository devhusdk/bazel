import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

public class StatCost {
  public static void main(String[] args) throws IOException {
    Path root = Path.of(args[0]);
    int limit = Integer.parseInt(args[1]);
    List<Path> files = new ArrayList<>();
    Files.walkFileTree(root, new SimpleFileVisitor<>() {
      public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
        if (a.isRegularFile()) files.add(f);
        return files.size() < limit ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
      }
      public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
    });
    Class<? extends BasicFileAttributes> type =
        System.getProperty("os.name").startsWith("Windows") ? DosFileAttributes.class : PosixFileAttributes.class;
    for (int round = 0; round < 5; round++) {
      long start = System.nanoTime();
      for (Path f : files) Files.readAttributes(f, type, LinkOption.NOFOLLOW_LINKS);
      System.out.printf("stat round %d: %d files, %.1f us per file%n", round, files.size(),
          (System.nanoTime() - start) / 1e3 / files.size());
    }
  }
}
