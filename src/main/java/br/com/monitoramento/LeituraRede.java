package br.com.monitoramento;

import java.time.Instant;

public record LeituraRede(String interfaceNome, String macAddress, long recebidos,
                         long enviados, long tempoNanos, Instant dataHora,
                         Long errosRecebidos, Long errosEnviados, Long descartesRecebidos,
                         String estadoOperacional, Long pacotesRecebidos, Long pacotesEnviados) {
}
