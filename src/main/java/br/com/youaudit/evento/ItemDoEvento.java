package br.com.youaudit.evento;

import br.com.youaudit.coleta.TipoConteudo;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/** Um item da entrega no evento (módulo, aula, bônus ou certificado). Os {@code @Size} repetem o tamanho das colunas do banco. */
public record ItemDoEvento(
        @NotNull TipoConteudo tipo,
        @NotBlank @Size(max = 255) String titulo,
        @Size(max = 4000) String descricao,
        @PositiveOrZero @JsonProperty("duracao_min") Integer duracaoMin) {
}
