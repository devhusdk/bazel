package probe;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A minimal JSON-protocol persistent worker: writes "ok" to the path in its last argument. */
public class ProbeWorker {
  private static final Pattern ID = Pattern.compile("\"requestId\"\\s*:\\s*(\\d+)");
  private static final Pattern LAST_ARG = Pattern.compile("\"([^\"]*)\"\\s*\\]");

  public static void main(String[] args) throws Exception {
    PrintStream out = System.out;
    System.setOut(System.err);
    System.err.println("java.home=" + System.getProperty("java.home"));
    BufferedReader in =
        new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    String line;
    while ((line = in.readLine()) != null) {
      if (line.isBlank()) {
        continue;
      }
      Matcher id = ID.matcher(line);
      String requestId = id.find() ? id.group(1) : "0";
      Matcher arg = LAST_ARG.matcher(line);
      int exitCode = 1;
      if (arg.find()) {
        Files.writeString(Paths.get(arg.group(1)), "ok\n");
        exitCode = 0;
      }
      out.println("{\"exitCode\":" + exitCode + ",\"requestId\":" + requestId + "}");
      out.flush();
    }
  }
}
