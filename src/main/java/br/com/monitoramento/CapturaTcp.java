package br.com.monitoramento;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class CapturaTcp {
    private static final Map<String, String> CONTADORES = Map.of(
            "ListenDrops", "TCP ListenDrops", "ListenOverflows", "TCP ListenOverflows",
            "SyncookiesSent", "TCP SyncookiesSent");
    private final Path diretorio;
    private Map<String, Long> anterior = Map.of();
    private Instant anteriorEm;
    private long anteriorNanos;

    public CapturaTcp() {
        this(Path.of("/proc/net"));
    }

    CapturaTcp(Path diretorio) {
        this.diretorio = diretorio;
    }

    public List<MetricaRede> coletar() {
        return coletar(Instant.now(), System.nanoTime());
    }

    List<MetricaRede> coletar(Instant agora, long nanos) {
        var metricas = new ArrayList<MetricaRede>();
        var sockets = lerSockets();
        sockets.forEach((tipo, valor) -> metricas.add(new MetricaRede(tipo, valor, "conexoes", agora)));
        var contadores = lerContadores();
        boolean comparavel = anteriorEm != null && nanos > anteriorNanos && agora.isAfter(anteriorEm)
                && Math.abs(Duration.between(anteriorEm, agora).toNanos() - (nanos - anteriorNanos)) <= 1_000_000_000L;
        if (comparavel) {
            CONTADORES.forEach((campo, tipo) -> {
                Long atual = contadores.get(campo), antes = anterior.get(campo);
                if (atual != null && antes != null && atual >= antes) {
                    metricas.add(new MetricaRede(tipo, atual - antes, "eventos", agora));
                }
            });
        }
        anterior = contadores;
        anteriorEm = agora;
        anteriorNanos = nanos;
        return List.copyOf(metricas);
    }

    private Map<String, Long> lerSockets() {
        long[] quantidades = new long[2];
        boolean encontrou = false;
        try {
            for (String arquivo : List.of("tcp", "tcp6")) {
                Path caminho = diretorio.resolve(arquivo);
                if (!Files.isRegularFile(caminho)) continue;
                encontrou = true;
                try (var linhas = Files.lines(caminho)) {
                    linhas.skip(1).forEach(linha -> {
                        var campos = linha.strip().split("\\s+", 5);
                        if (campos.length < 4) return;
                        if (campos[3].equals("01")) quantidades[0]++;
                        if (campos[3].equals("03")) quantidades[1]++;
                    });
                }
            }
        } catch (IOException | UncheckedIOException erro) {
            return Map.of();
        }
        return encontrou ? Map.of("TCP ESTABLISHED", quantidades[0], "TCP SYN-RECV", quantidades[1]) : Map.of();
    }

    private Map<String, Long> lerContadores() {
        try {
            var linhas = Files.readAllLines(diretorio.resolve("netstat"));
            for (int i = 0; i + 1 < linhas.size(); i++) {
                if (!linhas.get(i).startsWith("TcpExt:") || !linhas.get(i + 1).startsWith("TcpExt:")) continue;
                var campos = linhas.get(i).strip().split("\\s+");
                var valores = linhas.get(i + 1).strip().split("\\s+");
                if (campos.length != valores.length) return Map.of();
                var resultado = new HashMap<String, Long>();
                for (int j = 1; j < campos.length; j++) {
                    if (!CONTADORES.containsKey(campos[j])) continue;
                    long valor = Long.parseUnsignedLong(valores[j]);
                    if (valor >= 0) resultado.put(campos[j], valor);
                }
                return resultado;
            }
        } catch (IOException | NumberFormatException erro) {
            return Map.of();
        }
        return Map.of();
    }
}
