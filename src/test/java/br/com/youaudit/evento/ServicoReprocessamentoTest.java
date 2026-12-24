package br.com.youaudit.evento;

import br.com.youaudit.coleta.Produto;
import br.com.youaudit.revisao.ConflitoException;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ServicoReprocessamentoTest {

    private final AuditoriaRepository auditorias = mock(AuditoriaRepository.class);
    private final ProcessadorAuditoria processador = mock(ProcessadorAuditoria.class);
    private final TaskExecutor executor = mock(TaskExecutor.class);
    private final ServicoReprocessamento servico = new ServicoReprocessamento(auditorias, processador, executor);

    @Test
    void auditoriaEmProcessamentoERecusadaSemAlterarNadaNemAgendar() {
        Auditoria auditoria = new Auditoria(new Produto("sim-001"), 1, "a".repeat(64), EntradaAuditoria.EVENTO, Instant.now());
        ReflectionTestUtils.setField(auditoria, "id", 7L);
        auditoria.setStatus(StatusAuditoria.FALHOU);
        when(auditorias.findFirstByProdutoIdOrderByVersaoDesc("sim-001")).thenReturn(Optional.of(auditoria));
        when(processador.estaProcessando(7L)).thenReturn(true);

        assertThatThrownBy(() -> servico.processar("sim-001"))
                .isInstanceOf(ConflitoException.class)
                .hasMessageContaining("já está em processamento");

        assertThat(auditoria.getStatus()).isEqualTo(StatusAuditoria.FALHOU);
        verifyNoInteractions(executor);
    }
}
