package edu.macalester.conceptual;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.UUID;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import edu.macalester.conceptual.context.HtmlPuzzlePrinter;
import edu.macalester.conceptual.context.PuzzleContext;

/**
 * A simple HTTP server that generates puzzle/solution pairs on demand. Used for official attempt
 * generation on the live site.
 */
public class Server {
    public static void main(String[] args) throws IOException {
        String versionInfo;
        try (var versionInfoStream = Server.class.getClassLoader().getResourceAsStream("git.properties")) {
            if (versionInfoStream == null) {
                throw new RuntimeException("git.properties is missing; did you build outside of Gradle?");
            }
            var props = new Properties();
            props.load(versionInfoStream);
            versionInfo = props.getProperty("git.commit.id");
        }

        int port = 12564;
        log("Starting puzzle server on port " + port + "...");
        var server = HttpServer.create(new InetSocketAddress("localhost", port), 0);

        String puzzlePath = "/puzzles/";
        server.createContext(puzzlePath, (req) -> {
            var puzzleName = req.getRequestURI().getPath().substring(puzzlePath.length());
            handleRequest(req, puzzleName, versionInfo);
        });

        // Puzzle generation isn't thread-safe. Single file! Single file, I said!
        server.setExecutor(Runnable::run);
        server.start();
        log("Puzzle server started");
    }

    private static void handleRequest(
        HttpExchange req,
        String puzzleName,
        String versionInfo
    ) throws IOException {
        int responseCode;
        String responseBody;
        try {
            var startTime = System.nanoTime();
            log("Generating puzzle: " + puzzleName);

            var puzzle = Puzzle.findByName(puzzleName);
            if(puzzle == null) {
                throw new RuntimeException("Unknown puzzle name: " + puzzleName);
            }
            var ctx = PuzzleContext.generate(puzzle.id(), puzzle.goalDifficulty());

            var responseWriter = new StringWriter(262144);  // Single-threaded, just use a big buffer
            var out = new HttpPrintWriter(responseWriter);
            var boundary = UUID.randomUUID().toString();

            emitMultipartHeader(out, "puzzle-info.json", "application/json", boundary);
            out.println(String.format(
                """
                {
                    "name": "%s",
                    "difficulty": %d,
                    "code": "%s",
                    "generatorVersion": "%s"
                }
                """,
                puzzle.name(),
                ctx.getDifficulty(),
                ctx.getPuzzleCode(),
                versionInfo
            ));

            emitPuzzle(ctx.cleanCopy(), out, boundary, false);
            emitPuzzle(ctx.cleanCopy(), out, boundary, true);

            emitMultipartEnd(out, boundary);

            responseCode = 200;
            responseBody = responseWriter.toString();
            req.getResponseHeaders().add("Content-Type", "multipart/form-data; boundary=" + boundary);

            log(String.format(
                "Generated %s puzzle with code: %s (%1.1fms)",
                puzzle.name(),
                ctx.getPuzzleCode(),
                (System.nanoTime() - startTime) / 1000_000.0
            ));
        } catch(Exception e) {
            responseCode = 500;
            req.getResponseHeaders().add("Content-Type", "text/plain; charset=UTF-8");
            var stackTrace = new StringWriter();
            e.printStackTrace(new HttpPrintWriter(stackTrace));
            responseBody = stackTrace.toString();
            log(stackTrace.toString());
        }

        var responseBytes = responseBody.getBytes(StandardCharsets.UTF_8);
        req.sendResponseHeaders(responseCode, responseBytes.length);
        try (var resWriter = req.getResponseBody()) {
            resWriter.write(responseBytes);
        }
    }

    private static void emitMultipartHeader(
        PrintWriter out,
        String name,
        String contentType,
        String boundary
    ) {
        out.println();
        out.println("--" + boundary);
        out.println("Content-Disposition: attachment; filename=\"" + name + "\"");
        out.println("Content-Type: " + contentType);
        out.println();
    }

    private static void emitMultipartEnd(
        PrintWriter out,
        String boundary
    ) {
        out.println();
        out.println("--" + boundary + "--");
    }

    private static void emitPuzzle(
        PuzzleContext ctx,
        PrintWriter out,
        String boundary,
        boolean solution
    ) throws IOException {
        emitMultipartHeader(
            out,
            (solution ? "solution" : "problem") + ".html",
            "text/html; charset=UTF-8",
            boundary
        );

        var puzzle = Puzzle.findByID(ctx.getPuzzleID());
        var puzzleOut = new HtmlPuzzlePrinter(out);
        String title = puzzle.description();
        if (solution) {
            ctx.enableSolution();
            title += ": Solution";
        } else {
            puzzleOut.enableCopyPasteObfuscation();
        }
        ctx.setPuzzleTitle(title);
        ctx.setOutput(puzzleOut);
        ctx.emitPuzzle(() -> puzzle.generate(ctx));
    }

    private static void log(String message) {
        System.err.println(message);
    }

    private static class HttpPrintWriter extends PrintWriter {
        public HttpPrintWriter(Writer out) {
            super(out);
        }

        @Override
        public void println() {
            super.print("\r\n");  // HTTP requires this regardless of platform
        }
    }
}
