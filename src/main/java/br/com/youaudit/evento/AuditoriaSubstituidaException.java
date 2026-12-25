package br.com.youaudit.evento;

/** O produto foi reenviado antes de esta auditoria terminar: o texto atual do produto já é de outra versão. */
public class AuditoriaSubstituidaException extends RuntimeException {

    public AuditoriaSubstituidaException() {
        super("substituída por uma versão mais nova: a página foi reenviada antes de esta auditoria terminar");
    }
}
