package br.com.youaudit.evento;

import br.com.youaudit.coleta.AtribuidorIdLink;
import br.com.youaudit.coleta.ColetaFalhouException;
import br.com.youaudit.coleta.ColetorPagina;
import br.com.youaudit.coleta.LimpadorTexto;
import br.com.youaudit.coleta.ResultadoColeta;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.function.Supplier;

/**
 * Passos 1 e 2 do pipeline (CONTRATOS.md §4): recebe o evento, obtém o texto da página, calcula o hash e decide
 * se abre uma nova auditoria.
 *
 * <p>Esta classe só PREPARA (id do link, hash da URL, download ou limpeza, hash do texto) e NÃO abre transação:
 * o download pode levar ~11 s e não deve segurar conexão nem trava do banco. A gravação fica no
 * {@link GravadorEvento}, numa transação curta, que trava o produto, calcula a versão e grava tudo junto.
 *
 * <p>Texto da página: se o evento traz URL, o {@link ColetorPagina} baixa a página e grava o snapshot, e o texto
 * do snapshot é o que vale (para o hash e, depois, para o trecho literal). Senão, usa {@code pagina_texto}.
 *
 * <p>Idempotência: se o hash é igual ao da ÚLTIMA auditoria do produto, e ela não falhou nem ficou com coleta
 * insuficiente, o evento é registrado como IGNORADO_MESMO_HASH e nada mais acontece. Comparar com a última (e não
 * com qualquer auditoria antiga) faz a página que volta a um texto anterior (A → B → A) ser auditada de novo.
 * Falha e coleta insuficiente não bloqueiam: reenviar tenta outra vez, para o produto nunca ficar preso.
 *
 * <p>Entrada LINK (formulário): o id é atribuído pelo {@link AtribuidorIdLink} ("link-NN") e o nome é o próprio id.
 *
 * <p>Auditoria EM_ANALISE criada → o {@link GravadorEvento} publica {@link AuditoriaCriada}; o
 * {@link AgendadorAuditoria} roda o resto do pipeline em segundo plano, depois do commit.
 * Limite conhecido: com URL, o DOWNLOAD ainda acontece dentro da requisição HTTP (até ~11 s), mas fora da transação.
 */
@Service
public class ServicoEvento {

    private static final Logger log = LoggerFactory.getLogger(ServicoEvento.class);

    private final LimpadorTexto limpador;
    private final CalculadoraHash calculadoraHash;
    private final ColetorPagina coletor;
    private final AtribuidorIdLink atribuidorIdLink;
    private final GravadorEvento gravador;

    public ServicoEvento(LimpadorTexto limpador, CalculadoraHash calculadoraHash, ColetorPagina coletor,
                         AtribuidorIdLink atribuidorIdLink, GravadorEvento gravador) {
        this.limpador = limpador;
        this.calculadoraHash = calculadoraHash;
        this.coletor = coletor;
        this.atribuidorIdLink = atribuidorIdLink;
        this.gravador = gravador;
    }

    /** Sem transação aqui: cada chamada ao {@link GravadorEvento} abre e fecha a sua (ver javadoc da classe). */
    public EventoResposta receber(EventoProdutoRequest pedido) {
        EntradaAuditoria entrada = pedido.entrada();
        TipoEvento tipo = pedido.tipo();
        String urlHash = pedido.produto().temUrl() ? calculadoraHash.sha256(pedido.produto().url().strip()) : null;
        ProdutoDoEvento dados = pedido.produto();
        if (entrada == EntradaAuditoria.LINK) {
            String id = atribuidorIdLink.idPara(urlHash);
            dados = dados.comIdENome(id, id);
        }
        ProdutoDoEvento produto = dados;

        String textoLimpo;
        String hash;
        if (produto.temUrl()) {
            ResultadoColeta coleta;
            try {
                coleta = coletor.coletar(produto.id(), produto.url());
            } catch (ColetaFalhouException e) {
                return comUmaNovaTentativa(produto.id(),
                        () -> gravador.registrarFalhaDeColeta(tipo, entrada, produto, urlHash, e.getMessage()));
            }
            textoLimpo = coleta.textoLimpo();
            hash = coleta.hash();
        } else {
            textoLimpo = limpador.limpar(produto.paginaTexto());
            if (textoLimpo.isEmpty()) {
                throw new PaginaVaziaException(produto.id());
            }
            hash = calculadoraHash.sha256(textoLimpo);
        }
        String texto = textoLimpo;
        return comUmaNovaTentativa(produto.id(),
                () -> gravador.registrarPagina(tipo, entrada, produto, urlHash, texto, hash));
    }

    /**
     * Dois eventos do MESMO produto NOVO ao mesmo tempo: os dois tentam inserir o produto e o banco recusa o segundo
     * (chave repetida). A transação dele foi desfeita inteira; uma nova tentativa, em transação nova, já acha o
     * produto, espera a trava e grava a versão seguinte. Se falhar de novo, o erro sobe (não é engolido).
     * Por que a exceção genérica: com Hibernate + H2 a chave repetida chega como DataIntegrityViolationException, e
     * não como DuplicateKeyException (testado em 04/12). Custo: outro erro de banco (ex.: NULL em coluna obrigatória)
     * é tentado uma vez a mais antes de subir.
     */
    private static EventoResposta comUmaNovaTentativa(String produtoId, Supplier<EventoResposta> gravacao) {
        try {
            return gravacao.get();
        } catch (DataIntegrityViolationException e) {
            log.info("Produto {}: gravação concorrente, tentando de novo", produtoId);
            return gravacao.get();
        }
    }
}
