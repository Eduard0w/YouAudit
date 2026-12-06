package br.com.youaudit.evento;

import br.com.youaudit.coleta.AtribuidorIdLink;
import br.com.youaudit.coleta.ColetorPagina;
import br.com.youaudit.coleta.ConteudoItem;
import br.com.youaudit.coleta.ConteudoItemRepository;
import br.com.youaudit.coleta.GravadorSnapshot;
import br.com.youaudit.coleta.LeitorRobots;
import br.com.youaudit.coleta.LimitadorRequisicoes;
import br.com.youaudit.coleta.LimpadorTexto;
import br.com.youaudit.coleta.Origem;
import br.com.youaudit.coleta.Produto;
import br.com.youaudit.coleta.ProdutoRepository;
import br.com.youaudit.coleta.ResolvedorDnsSistema;
import br.com.youaudit.coleta.ServidorHttpLocal;
import br.com.youaudit.coleta.StatusProduto;
import br.com.youaudit.coleta.TipoConteudo;
import br.com.youaudit.coleta.ValidadorDestino;
import br.com.youaudit.config.ColetaConfig;
import br.com.youaudit.config.RelogioConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static br.com.youaudit.coleta.ServidorHttpLocal.recurso;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Testes de INTEGRAÇÃO das transações do recebimento, com o H2 de verdade e SEM a transação de teste
 * ({@code NOT_SUPPORTED}): cada {@code receber()} faz commit (ou rollback) de verdade, as travas do banco valem e o
 * {@code @TransactionalEventListener(AFTER_COMMIT)} realmente dispara. Por isso o banco é limpo à mão depois de
 * cada teste.
 *
 * <p>O {@link AgendadorAuditoria} NÃO entra no contexto (rodaria a IA): no lugar dele, {@link OuvinteDeTeste} só
 * anota cada {@link AuditoriaCriada} recebida depois do commit.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({ServicoEvento.class, GravadorEvento.class, LimpadorTexto.class, CalculadoraHash.class, RelogioConfig.class,
        ColetaConfig.class, ColetorPagina.class, LeitorRobots.class, LimitadorRequisicoes.class, GravadorSnapshot.class,
        ValidadorDestino.class, ResolvedorDnsSistema.class, AtribuidorIdLink.class,
        ServicoEventoTransacaoTest.ConfigOuvinte.class})
class ServicoEventoTransacaoTest {

    private static final String PAGINA_A = "<p>Método Loja Lucrativa</p><p>40 aulas</p><p>Apenas R$ 297</p>";
    private static final String PAGINA_B = "<p>Método Loja Lucrativa</p><p>28 aulas</p><p>Apenas R$ 297</p>";

    private static ServidorHttpLocal servidor;

    @Autowired private ServicoEvento servico;
    @Autowired private AuditoriaRepository auditorias;
    @Autowired private EventoProdutoRepository eventos;
    @Autowired private ProdutoRepository produtos;
    @Autowired private ConteudoItemRepository conteudos;
    @Autowired private OuvinteDeTeste ouvinte;
    @Autowired private PlatformTransactionManager transacoes;

    /** Faz o papel do AgendadorAuditoria: só anota o que chegou depois do commit. */
    static class OuvinteDeTeste {
        final List<AuditoriaCriada> recebidos = new CopyOnWriteArrayList<>();

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        void aoCriar(AuditoriaCriada evento) {
            recebidos.add(evento);
        }
    }

    @TestConfiguration
    static class ConfigOuvinte {
        @Bean
        OuvinteDeTeste ouvinteDeTeste() {
            return new OuvinteDeTeste();
        }
    }

    @BeforeAll
    static void iniciarServidor() {
        servidor = ServidorHttpLocal.iniciar()
                .robots("User-agent: *\nDisallow:")
                .html("/longa", recurso("/paginas/pagina-longa.html"))
                .html("/curta", recurso("/paginas/pagina-curta.html"));
    }

    @AfterAll
    static void desligarServidor() {
        servidor.close();
    }

    @DynamicPropertySource
    static void propriedades(DynamicPropertyRegistry registro) throws IOException {
        String pasta = Files.createTempDirectory("youaudit-snapshots-teste").toString();
        registro.add("coleta.diretorio-snapshots", () -> pasta);
        registro.add("coleta.intervalo-minimo-ms", () -> "0");
        registro.add("coleta.ips-liberados-para-teste", () -> "127.0.0.1");
    }

    /** Sem a transação de teste, nada é desfeito sozinho: limpa na ordem das chaves estrangeiras. */
    @AfterEach
    void limparBanco() {
        eventos.deleteAll();
        auditorias.deleteAll();
        conteudos.deleteAll();
        produtos.deleteAll();
        ouvinte.recebidos.clear();
    }

    // ---------- caminhos normais, com commit de verdade ----------

    @Test
    void linkGravaProdutoAuditoriaEEventoEPublicaDepoisDoCommit() {
        EventoResposta r = servico.receber(new EventoProdutoRequest(TipoEvento.PRODUTO_ENVIADO, EntradaAuditoria.LINK,
                new ProdutoDoEvento(null, null, null, null, Origem.REAL, servidor.url("/longa"), null, null)));

        assertThat(r.produtoId()).isEqualTo("link-01");
        assertThat(r.statusAuditoria()).isEqualTo(StatusAuditoria.EM_ANALISE);
        assertThat(produtos.findById("link-01").orElseThrow().getStatus()).isEqualTo(StatusProduto.EM_ANALISE);
        assertThat(auditorias.findByProdutoIdOrderByVersaoAsc("link-01")).hasSize(1);
        assertThat(eventos.findByProdutoIdOrderByIdAsc("link-01")).hasSize(1);
        assertThat(ouvinte.recebidos).containsExactly(new AuditoriaCriada(r.auditoriaId(), "link-01", Origem.REAL));
    }

    @Test
    void textoGravaTudoEPublica() {
        EventoResposta r = servico.receber(eventoComTexto("sim-001", PAGINA_A, null));

        assertThat(r.versao()).isEqualTo(1);
        assertThat(auditorias.findById(r.auditoriaId())).isPresent();
        assertThat(ouvinte.recebidos).extracting(AuditoriaCriada::auditoriaId).containsExactly(r.auditoriaId());
    }

    @Test
    void textoCurtoPorPaginaTextoFicaEmAnaliseEPublica() {
        EventoResposta r = servico.receber(eventoComTexto("sim-001", "<p>Curto</p>", null));

        assertThat(r.statusAuditoria()).isEqualTo(StatusAuditoria.EM_ANALISE);
        assertThat(ouvinte.recebidos).hasSize(1);
    }

    @Test
    void conteudoDuplicadoRegistraIgnoradoSemNovaAuditoriaNemPublicacao() {
        servico.receber(eventoComTexto("sim-001", PAGINA_A, null));
        EventoResposta segunda = servico.receber(eventoComTexto("sim-001", PAGINA_A, null));

        assertThat(segunda.resultado()).isEqualTo(ResultadoEvento.IGNORADO_MESMO_HASH);
        assertThat(auditorias.findByProdutoIdOrderByVersaoAsc("sim-001")).hasSize(1);
        assertThat(eventos.findByProdutoIdOrderByIdAsc("sim-001")).extracting(EventoProduto::getResultado)
                .containsExactly(ResultadoEvento.PROCESSADO, ResultadoEvento.IGNORADO_MESMO_HASH);
        assertThat(ouvinte.recebidos).hasSize(1);
    }

    @Test
    void falhaNaColetaFicaGravadaMesmoSemTransacaoAnteriorENaoPublica() {
        EventoResposta r = servico.receber(eventoComUrl("pagina-03", servidor.url("/nao-existe")));

        assertThat(r.statusAuditoria()).isEqualTo(StatusAuditoria.FALHOU);
        Auditoria a = auditorias.findById(r.auditoriaId()).orElseThrow();
        assertThat(a.getStatus()).isEqualTo(StatusAuditoria.FALHOU);
        assertThat(a.getMotivoFalha()).contains("HTTP 404");
        assertThat(produtos.findById("pagina-03").orElseThrow().getStatus()).isEqualTo(StatusProduto.AGUARDANDO_DECISAO);
        assertThat(eventos.findByProdutoIdOrderByIdAsc("pagina-03")).hasSize(1);
        assertThat(ouvinte.recebidos).isEmpty();
    }

    @Test
    void coletaInsuficienteFicaAguardandoDecisaoENaoPublica() {
        EventoResposta r = servico.receber(eventoComUrl("pagina-02", servidor.url("/curta")));

        assertThat(r.statusAuditoria()).isEqualTo(StatusAuditoria.COLETA_INSUFICIENTE);
        assertThat(produtos.findById("pagina-02").orElseThrow().getStatus()).isEqualTo(StatusProduto.AGUARDANDO_DECISAO);
        assertThat(ouvinte.recebidos).isEmpty();
    }

    // ---------- rollback ----------

    @Test
    void falhaNaGravacaoDesfazTudoENaoPublica() {
        servico.receber(eventoComTexto("sim-001", PAGINA_A, new ConteudoDoEvento(List.of(
                new ItemDoEvento(TipoConteudo.MODULO, "Módulo 1", null, null)))));
        ouvinte.recebidos.clear();

        // Item sem tipo: a coluna é NOT NULL, então o banco recusa no meio da gravação, DEPOIS de o produto ter sido
        // alterado e a entrega antiga apagada dentro da transação.
        ConteudoDoEvento entregaInvalida = new ConteudoDoEvento(List.of(new ItemDoEvento(null, "Aula", null, null)));
        assertThatThrownBy(() -> servico.receber(eventoComTexto("sim-001", PAGINA_B, entregaInvalida)))
                .isInstanceOf(DataIntegrityViolationException.class);

        Produto produto = produtos.findById("sim-001").orElseThrow();
        assertThat(produto.getPaginaTexto()).contains("40 aulas");
        assertThat(produto.getVersaoAtual()).isEqualTo(1);
        assertThat(conteudos.findByProdutoId("sim-001")).extracting(ConteudoItem::getTitulo).containsExactly("Módulo 1");
        assertThat(auditorias.findByProdutoIdOrderByVersaoAsc("sim-001")).hasSize(1);
        assertThat(eventos.findByProdutoIdOrderByIdAsc("sim-001")).hasSize(1);
        assertThat(ouvinte.recebidos).isEmpty();
    }

    @Test
    void publicacaoSoAconteceDepoisDoCommitDaTransacaoQueGravou() {
        // Chamado dentro de uma transação externa, receber() entra nela: o aviso só pode sair quando ELA fizer commit.
        new TransactionTemplate(transacoes).executeWithoutResult(s -> {
            servico.receber(eventoComTexto("sim-001", PAGINA_A, null));
            assertThat(ouvinte.recebidos).isEmpty();
        });

        assertThat(ouvinte.recebidos).hasSize(1);
    }

    @Test
    void rollbackNaoPublicaNemGrava() {
        new TransactionTemplate(transacoes).executeWithoutResult(s -> {
            servico.receber(eventoComTexto("sim-001", PAGINA_A, null));
            s.setRollbackOnly();
        });

        assertThat(ouvinte.recebidos).isEmpty();
        assertThat(produtos.findById("sim-001")).isEmpty();
        assertThat(auditorias.count()).isZero();
        assertThat(eventos.count()).isZero();
    }

    // ---------- concorrência ----------

    @Test
    void eventosSimultaneosDeUmProdutoNovoRecebemVersoesDiferentes() throws Exception {
        int quantidade = 8;
        List<EventoResposta> respostas = emParalelo(quantidade,
                i -> eventoComTexto("sim-001", "<p>Página número " + i + "</p>", null));

        assertThat(respostas).extracting(EventoResposta::resultado).containsOnly(ResultadoEvento.PROCESSADO);
        List<Integer> versoes = auditorias.findByProdutoIdOrderByVersaoAsc("sim-001").stream()
                .map(Auditoria::getVersao).toList();
        assertThat(versoes).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(produtos.findById("sim-001").orElseThrow().getVersaoAtual()).isEqualTo(quantidade);
        assertThat(eventos.findByProdutoIdOrderByIdAsc("sim-001")).hasSize(quantidade);
        assertThat(ouvinte.recebidos).hasSize(quantidade);
    }

    @Test
    void mesmaPaginaEnviadaAoMesmoTempoViraUmaVersaoSoEOsOutrosSaoIgnorados() throws Exception {
        servico.receber(eventoComTexto("sim-001", PAGINA_A, null));

        List<EventoResposta> respostas = emParalelo(4, i -> eventoComTexto("sim-001", PAGINA_B, null));

        assertThat(respostas).filteredOn(r -> r.resultado() == ResultadoEvento.PROCESSADO).hasSize(1);
        assertThat(respostas).filteredOn(r -> r.resultado() == ResultadoEvento.IGNORADO_MESMO_HASH).hasSize(3);
        assertThat(auditorias.findByProdutoIdOrderByVersaoAsc("sim-001")).extracting(Auditoria::getVersao)
                .containsExactly(1, 2);
    }

    @Test
    void bancoRecusaDuasAuditoriasComAMesmaVersaoDoMesmoProduto() {
        servico.receber(eventoComTexto("sim-001", PAGINA_A, null));
        Produto produto = produtos.findById("sim-001").orElseThrow();

        assertThatThrownBy(() -> auditorias.saveAndFlush(
                new Auditoria(produto, 1, "b".repeat(64), EntradaAuditoria.EVENTO, Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(auditorias.findByProdutoIdOrderByVersaoAsc("sim-001")).hasSize(1);
    }

    /** Dispara os pedidos em threads separadas, todas liberadas no mesmo instante, e devolve as respostas. */
    private List<EventoResposta> emParalelo(int quantidade, java.util.function.IntFunction<EventoProdutoRequest> pedido)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(quantidade);
        try {
            CountDownLatch largada = new CountDownLatch(1);
            List<Future<EventoResposta>> futuros = new ArrayList<>();
            for (int i = 0; i < quantidade; i++) {
                EventoProdutoRequest p = pedido.apply(i);
                futuros.add(pool.submit(() -> {
                    largada.await();
                    return servico.receber(p);
                }));
            }
            largada.countDown();
            List<EventoResposta> respostas = new ArrayList<>();
            for (Future<EventoResposta> f : futuros) {
                respostas.add(f.get(30, TimeUnit.SECONDS));
            }
            return respostas;
        } finally {
            pool.shutdownNow();
        }
    }

    private static EventoProdutoRequest eventoComTexto(String id, String pagina, ConteudoDoEvento conteudo) {
        return new EventoProdutoRequest(TipoEvento.PRODUTO_ENVIADO, new ProdutoDoEvento(
                id, "Método Loja Lucrativa", "curso", new BigDecimal("297.00"), Origem.SIMULADO, null, pagina, conteudo));
    }

    private static EventoProdutoRequest eventoComUrl(String id, String url) {
        return new EventoProdutoRequest(TipoEvento.PRODUTO_ENVIADO, new ProdutoDoEvento(
                id, "Produto", "curso", new BigDecimal("297.00"), Origem.REAL, url, null, null));
    }
}
