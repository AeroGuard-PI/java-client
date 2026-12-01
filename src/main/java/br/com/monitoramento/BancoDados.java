package br.com.monitoramento;

import oshi.hardware.NetworkIF.IfOperStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class BancoDados {
    private static final long MAX_INTEIRO_EXATO = (1L << 53) - 1;
    public int salvar(Maquina maquina, String cnpj, List<MetricaRede> metricas) throws SQLException {
        return salvar(maquina, cnpj, metricas, List.of());
    }

    public int salvar(Maquina maquina, String cnpj, List<MetricaRede> metricas,
                      List<IntervaloRede> intervalos) throws SQLException {
        try (var conexao = Conexao.abrir()) {
            conexao.setAutoCommit(false);
            try {
                int empresaId = buscarEmpresa(conexao, cnpj);
                int maquinaId = buscarOuCadastrarMaquina(conexao, maquina, empresaId);
                int componenteId = buscarRede(conexao);
                int configuracaoId = buscarConfiguracao(conexao, maquinaId, componenteId);
                int quantidade = 0;
                if (configuracaoId != 0) {
                    quantidade = inserirCapturas(conexao, maquinaId, componenteId, configuracaoId, metricas);
                    inserirIntervalos(conexao, maquinaId, componenteId, configuracaoId, intervalos);
                }
                conexao.commit();
                return quantidade;
            } catch (SQLException | RuntimeException erro) {
                conexao.rollback();
                throw erro;
            }
        }
    }

    public ConfiguracaoSlack buscarConfiguracaoSlack(String cnpj) throws SQLException {
        var sql = """
                SELECT s.ativo, s.canal, s.modo, s.nivel_minimo, s.cooldown_min
                FROM configuracao_slack s JOIN empresa e ON e.id = s.empresa_id
                WHERE e.cnpj = ?
                """;
        try (var conexao = Conexao.abrir(); var consulta = preparar(conexao, sql)) {
            consulta.setString(1, cnpj);
            try (var resultado = consulta.executeQuery()) {
                if (!resultado.next()) {
                    return null;
                }
                return new ConfiguracaoSlack(resultado.getBoolean("ativo"), resultado.getString("canal"),
                        ConfiguracaoSlack.Modo.valueOf(resultado.getString("modo")),
                        NotificacaoRede.Nivel.valueOf(resultado.getString("nivel_minimo")),
                        resultado.getInt("cooldown_min"));
            }
        }
    }

    public List<NotificacaoRede> buscarAlertasRede(String cnpj, String mac, Instant inicio) throws SQLException {
        var sql = """
                SELECT h.id, c.tipo, c.valor, c.unidade_medida, c.data_hora,
                    CASE WHEN d.nivel_alerta = 'ALERTA' THEN 'ALERTA' ELSE 'CRITICO' END AS nivel
                FROM historico_alerta h
                JOIN captura c ON c.id = h.maquina_captura_id AND c.id = h.componentes_captura_id
                JOIN maquina m ON m.id = c.maquina_id
                JOIN empresa e ON e.id = m.fkEmpresa
                JOIN componentes componente ON componente.id = c.componentes_id
                JOIN discretizacao d ON d.id = h.discretizacao_id AND d.empresa_id = e.id
                JOIN configuracao_maquina configuracao ON configuracao.id = d.config_maquina_id
                    AND configuracao.id = c.configuracao_maquina_maquina_id
                    AND configuracao.id = c.configuracao_maquina_componentes_id
                    AND configuracao.maquina_captura_id = c.maquina_id
                    AND configuracao.componentes_id = c.componentes_id
                WHERE e.cnpj = ? AND componente.nome = 'Rede' AND h.data_hora >= ?
                    AND LOWER(REPLACE(REPLACE(TRIM(m.macAddress), ':', ''), '-', '')) = ?
                    AND d.nivel_alerta IN ('ALERTA', 'CRITICO', 'CRÍTICO')
                ORDER BY h.id DESC LIMIT 100
                """;
        try (var conexao = Conexao.abrir(); var consulta = preparar(conexao, sql)) {
            consulta.setString(1, cnpj);
            consulta.setTimestamp(2, Timestamp.from(inicio));
            consulta.setString(3, mac.replace(":", "").replace("-", "").toLowerCase(Locale.ROOT));
            try (var resultado = consulta.executeQuery()) {
                var alertas = new ArrayList<NotificacaoRede>();
                while (resultado.next()) {
                    var metrica = new MetricaRede(resultado.getString("tipo"), resultado.getDouble("valor"),
                            resultado.getString("unidade_medida"), resultado.getTimestamp("data_hora").toInstant());
                    alertas.add(new NotificacaoRede(resultado.getLong("id"), metrica,
                            NotificacaoRede.Nivel.valueOf(resultado.getString("nivel"))));
                }
                return List.copyOf(alertas);
            }
        }
    }

    private int buscarEmpresa(Connection conexao, String cnpj) throws SQLException {
        var sql = "SELECT id FROM empresa WHERE cnpj = ?";
        try (var consulta = preparar(conexao, sql)) {
            consulta.setString(1, cnpj);
            try (var resultado = consulta.executeQuery()) {
                if (!resultado.next()) {
                    throw new SQLException("Empresa não encontrada. Confira EMPRESA_CNPJ.");
                }
                return resultado.getInt("id");
            }
        }
    }

    private int buscarOuCadastrarMaquina(Connection conexao, Maquina maquina, int empresaId) throws SQLException {
        int id = buscarMaquina(conexao, maquina.macAddress(), empresaId);
        if (id == 0) {
            var sql = """
                    INSERT INTO maquina (hostname, so, macAddress, fkEmpresa)
                    VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE hostname = hostname
                    """;
            try (var inserir = preparar(conexao, sql)) {
                inserir.setString(1, maquina.hostname());
                inserir.setString(2, maquina.sistema());
                inserir.setString(3, maquina.macAddress());
                inserir.setInt(4, empresaId);
                inserir.executeUpdate();
            }
            id = buscarMaquina(conexao, maquina.macAddress(), empresaId);
            if (id == 0) {
                throw new SQLException("Não foi possível identificar a máquina cadastrada.");
            }
        }
        try (var atualizar = preparar(conexao, "UPDATE maquina SET hostname = ?, so = ? WHERE id = ?")) {
            atualizar.setString(1, maquina.hostname());
            atualizar.setString(2, maquina.sistema());
            atualizar.setInt(3, id);
            atualizar.executeUpdate();
        }
        return id;
    }

    private int buscarMaquina(Connection conexao, String mac, int empresaId) throws SQLException {
        var sql = """
                SELECT id FROM maquina
                WHERE fkEmpresa = ?
                    AND LOWER(REPLACE(REPLACE(TRIM(macAddress), ':', ''), '-', '')) = ?
                FOR UPDATE
                """;
        try (var consulta = preparar(conexao, sql)) {
            consulta.setInt(1, empresaId);
            consulta.setString(2, mac.replace(":", ""));
            try (var resultado = consulta.executeQuery()) {
                if (!resultado.next()) {
                    return 0;
                }
                int id = resultado.getInt("id");
                if (resultado.next()) {
                    throw new SQLException("Há mais de um cadastro para o mesmo MAC. Corrija o banco.");
                }
                return id;
            }
        }
    }

    private int buscarRede(Connection conexao) throws SQLException {
        try (var consulta = preparar(conexao, "SELECT id FROM componentes WHERE nome = ?")) {
            consulta.setString(1, "Rede");
            try (var resultado = consulta.executeQuery()) {
                if (!resultado.next()) {
                    throw new SQLException("Cadastre o componente Rede no banco.");
                }
                int id = resultado.getInt("id");
                if (resultado.next()) {
                    throw new SQLException("Existe mais de um componente chamado Rede.");
                }
                return id;
            }
        }
    }

    private int buscarConfiguracao(Connection conexao, int maquinaId, int componenteId) throws SQLException {
        var sql = """
                SELECT id, disponibilidade FROM configuracao_maquina
                WHERE maquina_captura_id = ? AND componentes_id = ?
                ORDER BY data_hora DESC, id DESC LIMIT 1 FOR UPDATE
                """;
        try (var consulta = preparar(conexao, sql)) {
            consulta.setInt(1, maquinaId);
            consulta.setInt(2, componenteId);
            try (var resultado = consulta.executeQuery()) {
                if (resultado.next()) {
                    return resultado.getInt("disponibilidade") == 1 ? resultado.getInt("id") : 0;
                }
            }
        }
        var inserirSql = """
                INSERT INTO configuracao_maquina (disponibilidade, maquina_captura_id, componentes_id)
                VALUES (1, ?, ?)
                """;
        try (var inserir = conexao.prepareStatement(inserirSql, Statement.RETURN_GENERATED_KEYS)) {
            inserir.setQueryTimeout(3);
            inserir.setInt(1, maquinaId);
            inserir.setInt(2, componenteId);
            inserir.executeUpdate();
            try (var chaves = inserir.getGeneratedKeys()) {
                if (chaves.next()) {
                    return chaves.getInt(1);
                }
                throw new SQLException("Não foi possível obter o ID da configuração.");
            }
        }
    }

    private int inserirCapturas(Connection conexao, int maquinaId, int componenteId,
                                int configuracaoId, List<MetricaRede> metricas) throws SQLException {
        if (metricas.isEmpty()) {
            return 0;
        }
        var sql = """
                INSERT INTO captura (tipo, valor, data_hora, unidade_medida, maquina_id,
                    componentes_id, configuracao_maquina_maquina_id, configuracao_maquina_componentes_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (var inserir = preparar(conexao, sql)) {
            for (var metrica : metricas) {
                inserir.setString(1, metrica.tipo());
                inserir.setDouble(2, metrica.valor());
                inserir.setTimestamp(3, Timestamp.from(metrica.dataHora()));
                inserir.setString(4, metrica.unidade());
                inserir.setInt(5, maquinaId);
                inserir.setInt(6, componenteId);
                inserir.setInt(7, configuracaoId);
                inserir.setInt(8, configuracaoId);
                inserir.addBatch();
            }
            var resultados = inserir.executeBatch();
            for (int resultado : resultados) {
                if (resultado != 1 && resultado != Statement.SUCCESS_NO_INFO) {
                    throw new SQLException("Uma captura não foi gravada.");
                }
            }
        }
        return metricas.size();
    }

    private void inserirIntervalos(Connection conexao, int maquinaId, int componenteId, int configuracaoId,
                                   List<IntervaloRede> intervalos) throws SQLException {
        if (intervalos.isEmpty()) {
            return;
        }
        var sql = """
                INSERT INTO captura (tipo, valor, data_hora, unidade_medida, maquina_id,
                    componentes_id, configuracao_maquina_maquina_id, configuracao_maquina_componentes_id, descricao)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (var inserir = preparar(conexao, sql)) {
            inserir.setInt(5, maquinaId);
            inserir.setInt(6, componenteId);
            inserir.setInt(7, configuracaoId);
            inserir.setInt(8, configuracaoId);
            for (var intervalo : intervalos) {
                var nome = intervalo.interfaceNome();
                var instante = intervalo.coletadoEm();
                adicionarDetalhe(inserir, "Coletado - " + nome, instante.toEpochMilli(), "epoch_ms", instante, intervalo.motivo());
                if (intervalo.estadoOperacional() != null) {
                    adicionarDetalhe(inserir, "Estado - " + nome,
                            (long) IfOperStatus.valueOf(intervalo.estadoOperacional()).getValue(), "estado", instante, intervalo.estadoOperacional());
                }
                adicionarDetalhe(inserir, "Inicio - " + nome, intervalo.inicio() == null ? null : intervalo.inicio().toEpochMilli(), "epoch_ms", instante, null);
                adicionarDetalhe(inserir, "Duracao - " + nome, intervalo.duracaoNanos(), "ns", instante, null);
                adicionarDetalhe(inserir, "RX bytes - " + nome, intervalo.recebidos(), "bytes", instante, null);
                adicionarDetalhe(inserir, "TX bytes - " + nome, intervalo.enviados(), "bytes", instante, null);
                adicionarDetalhe(inserir, "RX erros - " + nome, intervalo.errosRecebidos(), "eventos", instante, null);
                adicionarDetalhe(inserir, "TX erros - " + nome, intervalo.errosEnviados(), "eventos", instante, null);
                adicionarDetalhe(inserir, "RX drops - " + nome, intervalo.descartesRecebidos(), "eventos", instante, null);
            }
            for (int resultado : inserir.executeBatch()) {
                if (resultado != 1 && resultado != Statement.SUCCESS_NO_INFO) {
                    throw new SQLException("Um detalhe de rede não foi gravado.");
                }
            }
        }
    }

    private void adicionarDetalhe(PreparedStatement inserir, String tipo, Long valor, String unidade,
                                 Instant instante, String descricao) throws SQLException {
        if (valor == null || valor < 0 || valor > MAX_INTEIRO_EXATO) {
            return;
        }
        inserir.setString(1, tipo);
        inserir.setDouble(2, valor.doubleValue());
        inserir.setTimestamp(3, Timestamp.from(instante));
        inserir.setString(4, unidade);
        inserir.setString(9, descricao);
        inserir.addBatch();
    }

    private PreparedStatement preparar(Connection conexao, String sql) throws SQLException {
        var comando = conexao.prepareStatement(sql);
        comando.setQueryTimeout(3);
        return comando;
    }
}
