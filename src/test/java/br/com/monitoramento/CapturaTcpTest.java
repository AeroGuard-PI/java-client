package br.com.monitoramento;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class CapturaTcpTest {
    @TempDir Path diretorio;

    private void escrever(long drops, long overflow, long cookies) throws Exception {
        Files.writeString(diretorio.resolve("tcp"), "sl local_address rem_address st queue\n0: A B 01 0\n1: C D 03 0\n2: E F 0A 0\n");
        Files.writeString(diretorio.resolve("tcp6"), "sl local_address rem_address st queue\n0: A B 01 0\n");
        Files.writeString(diretorio.resolve("netstat"), "TcpExt: ListenDrops ListenOverflows SyncookiesSent\nTcpExt: " + drops + " " + overflow + " " + cookies + "\n");
    }

    @Test
    void separaSocketsECalculaDeltasSemDuplicarInterfaces() throws Exception {
        escrever(10, 20, 30);
        var captura = new CapturaTcp(diretorio);
        var agora = Instant.parse("2026-11-27T12:00:00Z");
        var primeira = captura.coletar(agora, 1_000_000_000L);
        assertEquals(2, primeira.size());
        assertEquals(2, primeira.stream().filter(m -> m.tipo().equals("TCP ESTABLISHED")).findFirst().orElseThrow().valor());
        escrever(13, 21, 35);
        var segunda = captura.coletar(agora.plusSeconds(5), 6_000_000_000L);
        assertEquals(3, segunda.stream().filter(m -> m.tipo().equals("TCP ListenDrops")).findFirst().orElseThrow().valor());
        assertEquals(5, segunda.size());
    }

    @Test
    void ausenciaReinicioESaltoDeRelogioNaoProduzemDeltasInventados() throws Exception {
        var captura = new CapturaTcp(diretorio);
        var agora = Instant.parse("2026-11-27T12:00:00Z");
        assertTrue(captura.coletar(agora, 1).isEmpty());
        escrever(10, 20, 30);
        assertEquals(2, captura.coletar(agora.plusSeconds(5), 5_000_000_001L).size());
        escrever(0, 0, 0);
        assertEquals(2, captura.coletar(agora.plusSeconds(10), 10_000_000_001L).size());
        escrever(100, 100, 100);
        assertEquals(2, captura.coletar(agora.plusSeconds(40), 15_000_000_001L).size());
    }
}
