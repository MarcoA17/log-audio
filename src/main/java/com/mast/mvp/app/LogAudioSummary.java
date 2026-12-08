package com.mast.mvp.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LogAudioSummary {

    // Timestamps de Java/Spring, Kong/Nginx (2026/12/08 10:00:00) y prefijos de Docker Compose (servicio-1 | )
    private static final Pattern LOG_START_PATTERN = Pattern.compile(
            "^(?:[a-zA-Z0-9_.-]+\\s*\\|\\s*)?(?:\\d{4}[-/]\\d{2}[-/]\\d{2}[T\\s]\\d{2}:\\d{2}:\\d{2}|Traceback \\(most recent call last\\):)"
    );

    // Frame Java: at com.pkg.Clase.metodo(Archivo.java:123)
    private static final Pattern JAVA_FRAME_PATTERN = Pattern.compile(
            "^\\s*at\\s+([\\w.$]+)\\(([\\w.$]+\\.java:\\d+)\\)"
    );

    // Frame Python/Django: File "/ruta/views.py", line 42, in mi_vista
    private static final Pattern PYTHON_FRAME_PATTERN = Pattern.compile(
            "^\\s*File\\s+\"([^\"]+\\.py)\",\\s+line\\s+(\\d+)(?:,\\s+in\\s+([\\w_]+))?"
    );

    // Frame Angular/TS/JS: src/app/component.ts:45:12 o at metodo (src/app/service.ts:30:5)
    private static final Pattern TS_FRAME_PATTERN = Pattern.compile(
            "(?:^\\s*at\\s+[^\\(]+\\(|^\\s*)([\\w./-]+\\.(?:ts|js|html):\\d+(?::\\d+)?)"
    );

    // Códigos de error HTTP / Gateway / Kong
    private static final Pattern GATEWAY_STATUS_PATTERN = Pattern.compile(
            "\\b(500|502|503|504)\\b"
    );

    public static void main(String[] args) throws Exception {
        String filePath = null;
        String appPackage = "";
        boolean watch = false;
        boolean speak = false;
        String voice = null;
        int maxCauseLength = 160;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--file":
                    if (i + 1 < args.length) filePath = args[++i];
                    break;
                case "--pkg":
                    if (i + 1 < args.length) appPackage = args[++i];
                    break;
                case "--watch":
                    watch = true;
                    break;
                case "--speak":
                    speak = true;
                    break;
                case "--voice":
                    if (i + 1 < args.length) voice = args[++i];
                    break;
                case "--max-len":
                    if (i + 1 < args.length) maxCauseLength = Integer.parseInt(args[++i]);
                    break;
                default:
                    break;
            }
        }

        if (watch) {
            runWatchMode(appPackage, speak, voice, maxCauseLength);
            return;
        }

        List<String> lines;
        if (filePath != null && !filePath.isBlank()) {
            lines = Files.readAllLines(Path.of(filePath), StandardCharsets.UTF_8);
        } else {
            lines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lines.add(line);
                }
            }
        }

        String summary = summarizeAll(lines, appPackage, maxCauseLength);
        System.out.println(summary);
        if (speak && !summary.isBlank()) {
            speakText(summary, voice);
        }
    }

    private static void runWatchMode(String appPackage, boolean speak, String voice, int maxCauseLength) throws IOException {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "log-watch-flusher");
            t.setDaemon(true);
            return t;
        });

        final Object lock = new Object();
        final List<String> currentBlock = new ArrayList<>();
        final ScheduledFuture<?>[] pendingFlush = new ScheduledFuture<?>[1];

        Runnable flushTask = () -> {
            List<String> snapshot;
            synchronized (lock) {
                if (currentBlock.isEmpty()) return;
                snapshot = new ArrayList<>(currentBlock);
                currentBlock.clear();
            }
            processAndAnnounceBlock(snapshot, appPackage, speak, voice, maxCauseLength);
        };

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (lock) {
                    if (isNewLogEntry(line) && !currentBlock.isEmpty()) {
                        if (pendingFlush[0] != null) pendingFlush[0].cancel(false);
                        List<String> snapshot = new ArrayList<>(currentBlock);
                        currentBlock.clear();
                        currentBlock.add(line);
                        processAndAnnounceBlock(snapshot, appPackage, speak, voice, maxCauseLength);
                    } else {
                        currentBlock.add(line);
                    }

                    if (pendingFlush[0] != null) {
                        pendingFlush[0].cancel(false);
                    }
                    pendingFlush[0] = scheduler.schedule(flushTask, 450, TimeUnit.MILLISECONDS);
                }
            }
        } finally {
            synchronized (lock) {
                if (!currentBlock.isEmpty()) {
                    processAndAnnounceBlock(new ArrayList<>(currentBlock), appPackage, speak, voice, maxCauseLength);
                    currentBlock.clear();
                }
            }
            scheduler.shutdown();
        }
    }

    private static boolean isNewLogEntry(String line) {
        if (line == null || line.isBlank()) return false;
        return LOG_START_PATTERN.matcher(line).find();
    }

    private static void processAndAnnounceBlock(List<String> blockLines, String appPackage, boolean speak, String voice, int maxCauseLength) {
        if (blockLines.isEmpty()) return;
        String fullText = String.join("\n", blockLines);
        String firstLine = blockLines.get(0);

        if (!isErrorBlock(firstLine, fullText)) {
            return;
        }

        String summary = summarizeBlock(blockLines, appPackage, maxCauseLength);
        if (!summary.isBlank()) {
            System.out.println(summary);
            System.out.flush();
            if (speak) {
                speakText(summary, voice);
            }
        }
    }

    private static String summarizeAll(List<String> lines, String appPackage, int maxCauseLength) {
        List<List<String>> blocks = new ArrayList<>();
        List<String> current = new ArrayList<>();

        for (String line : lines) {
            if (isNewLogEntry(line) && !current.isEmpty()) {
                blocks.add(current);
                current = new ArrayList<>();
            }
            current.add(line);
        }
        if (!current.isEmpty()) {
            blocks.add(current);
        }

        List<String> summaries = new ArrayList<>();
        for (List<String> block : blocks) {
            String fullText = String.join("\n", block);
            if (!block.isEmpty() && isErrorBlock(block.get(0), fullText)) {
                String s = summarizeBlock(block, appPackage, maxCauseLength);
                if (!s.isBlank()) {
                    summaries.add(s);
                }
            }
        }

        if (summaries.isEmpty()) {
            return "No se detectaron errores en el registro.";
        }
        return String.join("\n", summaries);
    }

    private static boolean isErrorBlock(String firstLine, String fullText) {
        String upperFirst = firstLine.toUpperCase();
        if (upperFirst.contains(" INFO ") || upperFirst.contains(" DEBUG ") || upperFirst.contains(" TRACE ")) {
            return false;
        }

        String lower = fullText.toLowerCase();
        return lower.contains("error")
                || lower.contains("exception")
                || lower.contains("traceback (most recent call last)")
                || lower.contains("[crit]")
                || lower.contains("[emerg]")
                || lower.contains("fatal")
                || lower.contains("failed")
                || lower.contains("oomkilled")
                || lower.contains("crashloopbackoff")
                || lower.contains("upstream timed out")
                || lower.contains("connection refused")
                || GATEWAY_STATUS_PATTERN.matcher(fullText).find();
    }

    private static String summarizeBlock(List<String> block, String appPackage, int maxCauseLength) {
        String fullText = String.join("\n", block);
        String servicePrefix = extractDockerServicePrefix(block.get(0));
        String stack = detectStack(fullText);
        String errorType = classifyError(fullText, stack);
        String rootCause = extractRootCause(block, stack, maxCauseLength);
        String location = extractAppLocation(block, appPackage, stack);

        StringBuilder sb = new StringBuilder();
        if (!servicePrefix.isEmpty()) {
            sb.append("En contenedor ").append(servicePrefix).append(": ");
        }
        sb.append(errorType);

        if (!rootCause.isEmpty()) {
            sb.append(". Causa: ").append(rootCause);
        }
        if (!location.isEmpty()) {
            sb.append(". Ubicación: ").append(location);
        }
        return sb.toString();
    }

    private static String extractDockerServicePrefix(String firstLine) {
        int pipeIdx = firstLine.indexOf('|');
        if (pipeIdx > 0 && pipeIdx < 35) {
            String candidate = firstLine.substring(0, pipeIdx).trim();
            if (candidate.matches("[a-zA-Z0-9_.-]+")) {
                return candidate;
            }
        }
        return "";
    }

    private static String detectStack(String text) {
        if (text.contains("Traceback (most recent call last):") || PYTHON_FRAME_PATTERN.matcher(text).find()) {
            return "DJANGO";
        }
        if (text.contains("ERROR in ") || text.contains("TS2") || text.contains("NG8") || TS_FRAME_PATTERN.matcher(text).find()) {
            return "ANGULAR";
        }
        if (text.contains("[error]") || text.contains("upstream") || text.contains("kong") || GATEWAY_STATUS_PATTERN.matcher(text).find()) {
            return "KONG";
        }
        return "JAVA";
    }

    private static String classifyError(String text, String stack) {
        String lower = text.toLowerCase();

        // Base de datos / Conexión (transversal)
        if (lower.contains("connection refused") || lower.contains("could not connect to server") || lower.contains("hikaripool")) {
            return "Error de conexión a base de datos o servicio";
        }
        if (lower.contains("timed out") || lower.contains("timeout") || lower.contains("504")) {
            return "Error por tiempo de espera agotado (Timeout)";
        }
        if (lower.contains("502") || lower.contains("bad gateway") || lower.contains("upstream")) {
            return "Error de gateway o servicio upstream (502)";
        }
        if (lower.contains("503") || lower.contains("service unavailable")) {
            return "Servicio no disponible (503)";
        }

        // Django / Python
        if ("DJANGO".equals(stack)) {
            if (lower.contains("integrityerror")) return "Error de integridad en base de datos Django";
            if (lower.contains("operationalerror")) return "Error operacional de base de datos Django";
            if (lower.contains("doesnotexist")) return "Registro no encontrado en Django";
            if (lower.contains("validationerror")) return "Error de validación en Django";
            if (lower.contains("keyerror") || lower.contains("attributeerror")) return "Error de atributo o llave faltante en Python";
            return "Excepción en aplicación Django";
        }

        // Angular / TypeScript
        if ("ANGULAR".equals(stack)) {
            if (lower.contains("ts2") || lower.contains("type '")) return "Error de tipado en compilación Angular";
            if (lower.contains("ng8") || lower.contains("template parse")) return "Error en plantilla HTML de Angular";
            return "Error en aplicación Angular";
        }

        // Docker / Infraestructura
        if (lower.contains("oomkilled")) return "Contenedor detenido por falta de memoria (OOMKilled)";
        if (lower.contains("crashloopbackoff")) return "Contenedor reiniciándose en bucle (CrashLoopBackOff)";

        // Java / Spring
        if (lower.contains("nullpointerexception")) return "Error por referencia nula (NullPointerException)";
        if (lower.contains("sqlexception") || lower.contains("psqlexception")) return "Error de consulta SQL";
        if (lower.contains("illegalargumentexception")) return "Error de argumento inválido";
        if (lower.contains("accessdeniedexception") || lower.contains("403")) return "Error de permisos o acceso denegado";

        return "Error de ejecución";
    }

    private static String extractRootCause(List<String> block, String stack, int maxLen) {
        // 1. Java: buscar el último "Caused by:"
        String lastCausedBy = "";
        for (String line : block) {
            String trimmed = stripDockerPrefix(line).trim();
            if (trimmed.startsWith("Caused by:")) {
                lastCausedBy = trimmed.substring("Caused by:".length()).trim();
            }
        }
        if (!lastCausedBy.isEmpty()) {
            return cleanAndTruncate(lastCausedBy, maxLen);
        }

        // 2. Django/Python: la última línea no vacía del traceback suele contener ExceptionType: mensaje
        if ("DJANGO".equals(stack)) {
            for (int i = block.size() - 1; i >= 0; i--) {
                String trimmed = stripDockerPrefix(block.get(i)).trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("File ") && !trimmed.startsWith("Traceback")) {
                    return cleanAndTruncate(trimmed, maxLen);
                }
            }
        }

        // 3. Kong / Angular / Genérico: buscar la línea más descriptiva con error
        for (String line : block) {
            String trimmed = stripDockerPrefix(line).trim();
            String lower = trimmed.toLowerCase();
            if (lower.contains("[error]") || lower.contains("error:") || lower.contains("exception:") || lower.contains("upstream")) {
                return cleanAndTruncate(trimmed, maxLen);
            }
        }

        // 4. Respaldo: primera línea limpia
        return cleanAndTruncate(stripDockerPrefix(block.get(0)).trim(), maxLen);
    }

    private static String extractAppLocation(List<String> block, String appPackage, String stack) {
        // Java
        for (String line : block) {
            Matcher m = JAVA_FRAME_PATTERN.matcher(stripDockerPrefix(line));
            if (m.find()) {
                String fullClass = m.group(1);
                String fileLine = m.group(2);
                if (appPackage == null || appPackage.isBlank() || fullClass.startsWith(appPackage)) {
                    return fileLine;
                }
            }
        }

        // Django / Python (ignorar librerías de virtualenv o site-packages)
        String lastAppPyFrame = "";
        for (String line : block) {
            Matcher m = PYTHON_FRAME_PATTERN.matcher(stripDockerPrefix(line));
            if (m.find()) {
                String path = m.group(1);
                String lineNum = m.group(2);
                String func = m.group(3);
                if (!path.contains("site-packages") && !path.contains(".venv") && !path.contains("/usr/lib/python")) {
                    String shortFile = Path.of(path).getFileName().toString();
                    lastAppPyFrame = shortFile + " línea " + lineNum + (func != null ? " en " + func : "");
                }
            }
        }
        if (!lastAppPyFrame.isEmpty()) {
            return lastAppPyFrame;
        }

        // Angular / TS
        for (String line : block) {
            Matcher m = TS_FRAME_PATTERN.matcher(stripDockerPrefix(line));
            if (m.find()) {
                String ref = m.group(1);
                if (!ref.contains("node_modules")) {
                    return ref;
                }
            }
        }

        return "";
    }

    private static String stripDockerPrefix(String line) {
        int pipeIdx = line.indexOf('|');
        if (pipeIdx > 0 && pipeIdx < 35 && line.substring(0, pipeIdx).trim().matches("[a-zA-Z0-9_.-]+")) {
            return line.substring(pipeIdx + 1);
        }
        return line;
    }

    private static String cleanAndTruncate(String text, int maxLen) {
        // Quitar timestamps iniciales si quedaron pegados
        String cleaned = text.replaceFirst("^\\d{4}[-/]\\d{2}[-/]\\d{2}[T\\s]\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?\\s*", "");
        cleaned = cleaned.replaceAll("\\s+", " ").trim();
        if (cleaned.length() > maxLen) {
            return cleaned.substring(0, maxLen - 3) + "...";
        }
        return cleaned;
    }

    private static void speakText(String text, String voice) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("/usr/bin/say");
            if (voice != null && !voice.isBlank()) {
                cmd.add("-v");
                cmd.add(voice);
            }
            cmd.add(text);
            Process p = new ProcessBuilder(cmd).start();
            p.waitFor();
        } catch (Exception e) {
            System.err.println("No se pudo reproducir audio: " + e.getMessage());
        }
    }
}