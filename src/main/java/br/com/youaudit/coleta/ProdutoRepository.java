package br.com.youaudit.coleta;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/** Acesso ao banco da entidade {@link Produto}. O Spring gera a implementação a partir da interface. */
public interface ProdutoRepository extends JpaRepository<Produto, String> {

    /**
     * Busca o produto e TRAVA a linha até o fim da transação ({@code SELECT ... FOR UPDATE}). Outra transação que
     * pedir a mesma trava espera o commit desta. Usado ao receber um evento, para dois eventos do mesmo produto
     * não calcularem a mesma versão (evento.GravadorEvento).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Produto p where p.id = :id")
    Optional<Produto> buscarParaAtualizar(@Param("id") String id);

    Optional<Produto> findFirstByUrlHash(String urlHash);

    long countByIdStartingWith(String prefixo);
}
