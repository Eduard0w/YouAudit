package br.com.youaudit.evento;

import br.com.youaudit.coleta.ConteudoItem;
import br.com.youaudit.coleta.ConteudoItemRepository;
import br.com.youaudit.coleta.Produto;
import br.com.youaudit.coleta.ProdutoRepository;
import br.com.youaudit.coleta.StatusProduto;
import br.com.youaudit.config.ColetaPropriedades;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * A parte do passo 2 que GRAVA no banco, sempre numa transação curta (o download da página já aconteceu antes,
 * no {@link ServicoEvento}, fora de qualquer transação). Cada método público é "tudo ou nada": produto, entrega,
 * auditoria e evento são gravados juntos, ou nenhum deles.
 *
 * <p>Concorrência: a primeira coisa de cada método é TRAVAR a linha do produto ({@code SELECT ... FOR UPDATE}).
 * Dois eventos do mesmo produto ao mesmo tempo passam aqui um de cada vez: o segundo espera o commit do primeiro
 * e só então lê a última auditoria. Assim nunca calculam a mesma versão. A restrição única (produto, versão) em
 * {@link Auditoria} é a rede de segurança no banco.
 *
 * <p>É um bean separado do {@link ServicoEvento} de propósito: o {@code @Transactional} só funciona quando a
 * chamada passa pelo "proxy" do Spring, isto é, vem de OUTRO bean. Uma chamada {@code this.metodo()} dentro da
 * mesma classe pularia o proxy e rodaria sem transação.
 */
@Service
public class GravadorEvento {

    private final ColetaPropriedades propriedadesColeta;
    private final ProdutoRepository produtos;
    private final ConteudoItemRepository conteudos;
    private final EventoProdutoRepository eventos;
    private final AuditoriaRepository auditorias;
    private final Clock relogio;
    private final ApplicationEventPublisher publicador;

    public GravadorEvento(ColetaPropriedades propriedadesColeta, ProdutoRepository produtos,
                          ConteudoItemRepository conteudos, EventoProdutoRepository eventos,
                          AuditoriaRepository auditorias, Clock relogio, ApplicationEventPublisher publicador) {
        this.propriedadesColeta = propriedadesColeta;
        this.produtos = produtos;
        this.conteudos = conteudos;
        this.eventos = eventos;
        this.auditorias = auditorias;
        this.relogio = relogio;
        this.publicador = publicador;
    }

    /**
     * Página obtida (por URL ou por {@code pagina_texto}): ignora se é igual à última auditoria, senão abre a
     * próxima versão. Auditoria EM_ANALISE → publica {@link AuditoriaCriada}, que o {@link AgendadorAuditoria} só
     * recebe DEPOIS do commit (e nunca, se houver rollback).
     */
    @Transactional
    public EventoResposta registrarPagina(TipoEvento tipo, EntradaAuditoria entrada, ProdutoDoEvento dados,
                                          String urlHash, String textoLimpo, String hash) {
        Instant agora = Instant.now(relogio);
        Produto produto = travarOuCriar(dados, urlHash);
        Optional<Auditoria> ultima = auditorias.findFirstByProdutoIdOrderByVersaoDesc(produto.getId());

        if (mesmaPaginaDaUltimaAuditoria(ultima, hash)) {
            EventoProduto evento = eventos.save(
                    new EventoProduto(produto, tipo, hash, agora, ResultadoEvento.IGNORADO_MESMO_HASH));
            return new EventoResposta(evento.getId(), produto.getId(), ResultadoEvento.IGNORADO_MESMO_HASH, null, null,
                    null, entrada);
        }

        int versao = proximaVersao(ultima);
        aplicarDadosDoEvento(produto, dados, urlHash, versao);
        produto.setPaginaTexto(textoLimpo);
        produto.setPaginaHash(hash);
        Auditoria auditoria = new Auditoria(produto, versao, hash, entrada, agora);

        // A regra do mínimo vale só para a coleta por URL: as páginas fictícias de pagina_texto podem ser curtas.
        if (dados.temUrl() && textoLimpo.length() < propriedadesColeta.minimoCaracteres()) {
            auditoria.setStatus(StatusAuditoria.COLETA_INSUFICIENTE);
            auditoria.setMotivoFalha("texto limpo com " + textoLimpo.length() + " caracteres; mínimo configurado: "
                    + propriedadesColeta.minimoCaracteres());
            auditoria.setConcluidaEm(agora);
            produto.setStatus(StatusProduto.AGUARDANDO_DECISAO);
        } else {
            produto.setStatus(StatusProduto.EM_ANALISE);
        }

        substituirConteudo(produto, dados.conteudo());
        auditorias.save(auditoria);
        EventoProduto evento = eventos.save(new EventoProduto(produto, tipo, hash, agora, ResultadoEvento.PROCESSADO));
        if (auditoria.getStatus() == StatusAuditoria.EM_ANALISE) {
            // Passos 3 a 9 rodam em segundo plano, depois do commit (AgendadorAuditoria).
            publicador.publishEvent(new AuditoriaCriada(auditoria.getId(), produto.getId(), produto.getOrigem()));
        }
        return new EventoResposta(evento.getId(), produto.getId(), ResultadoEvento.PROCESSADO, auditoria.getId(),
                versao, auditoria.getStatus(), entrada);
    }

    /**
     * A página não pôde ser obtida: registra uma auditoria FALHOU (sem hash) com o motivo, para ficar na trilha
     * e aparecer para uma pessoa. O texto e a entrega da versão anterior, se houver, são mantidos.
     * Transação própria: não depende de nenhuma transação anterior (a coleta que falhou não roda em transação).
     */
    @Transactional
    public EventoResposta registrarFalhaDeColeta(TipoEvento tipo, EntradaAuditoria entrada, ProdutoDoEvento dados,
                                                 String urlHash, String motivo) {
        Instant agora = Instant.now(relogio);
        Produto produto = travarOuCriar(dados, urlHash);
        int versao = proximaVersao(auditorias.findFirstByProdutoIdOrderByVersaoDesc(produto.getId()));
        aplicarDadosDoEvento(produto, dados, urlHash, versao);
        produto.setStatus(StatusProduto.AGUARDANDO_DECISAO);

        Auditoria auditoria = new Auditoria(produto, versao, null, entrada, agora);
        auditoria.setStatus(StatusAuditoria.FALHOU);
        auditoria.setMotivoFalha("coleta: " + motivo);
        auditoria.setConcluidaEm(agora);
        auditorias.save(auditoria);

        EventoProduto evento = eventos.save(new EventoProduto(produto, tipo, null, agora, ResultadoEvento.PROCESSADO));
        return new EventoResposta(evento.getId(), produto.getId(), ResultadoEvento.PROCESSADO, auditoria.getId(),
                versao, StatusAuditoria.FALHOU, entrada);
    }

    /**
     * Produto existente: trava a linha até o fim da transação. Produto novo: grava JÁ (saveAndFlush), e a linha
     * recém-inserida também fica travada até o commit. Se outro pedido inseriu o mesmo id ao mesmo tempo, o banco
     * recusa a chave repetida (DataIntegrityViolationException) e o {@link ServicoEvento} tenta uma vez de novo.
     */
    private Produto travarOuCriar(ProdutoDoEvento dados, String urlHash) {
        return produtos.buscarParaAtualizar(dados.id()).orElseGet(() -> {
            Produto novo = new Produto(dados.id());
            aplicarDadosDoEvento(novo, dados, urlHash, 0); // nome e origem são obrigatórios no INSERT
            return produtos.saveAndFlush(novo);
        });
    }

    private static int proximaVersao(Optional<Auditoria> ultima) {
        return ultima.map(a -> a.getVersao() + 1).orElse(1);
    }

    private static boolean mesmaPaginaDaUltimaAuditoria(Optional<Auditoria> ultima, String hash) {
        return ultima
                .filter(a -> Objects.equals(a.getHashPagina(), hash))
                .filter(a -> a.getStatus() != StatusAuditoria.FALHOU)
                .filter(a -> a.getStatus() != StatusAuditoria.COLETA_INSUFICIENTE)
                .isPresent();
    }

    /**
     * Copia os dados cadastrais do evento. A URL NÃO é guardada no banco (regra 8): só o hash dela, e a URL fica
     * no snapshot, em data/real.
     */
    private static void aplicarDadosDoEvento(Produto produto, ProdutoDoEvento dados, String urlHash, int versao) {
        produto.setNome(dados.nome());
        produto.setCategoria(dados.categoria());
        produto.setPreco(dados.preco());
        produto.setOrigem(dados.origem());
        produto.setUrlHash(urlHash);
        produto.setVersaoAtual(versao);
    }

    /** A entrega da nova versão substitui a anterior. Sem conteúdo no evento, o produto fica sem entrega cadastrada. */
    private void substituirConteudo(Produto produto, ConteudoDoEvento conteudo) {
        conteudos.deleteByProdutoId(produto.getId());
        if (conteudo == null || conteudo.itens() == null) {
            return;
        }
        for (ItemDoEvento item : conteudo.itens()) {
            conteudos.save(new ConteudoItem(produto, item.tipo(), item.titulo(), item.descricao(), item.duracaoMin()));
        }
    }
}
