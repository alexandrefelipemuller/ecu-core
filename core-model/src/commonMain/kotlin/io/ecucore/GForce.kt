package io.ecucore

/**
 * Aceleração medida pelo aparelho que grava o log (não pela ECU), em g.
 *
 * @property longitudinal positivo acelerando, negativo freando; nulo enquanto a frente do carro não for conhecida.
 * @property lateral positivo para a direita (curva à direita); nulo junto com [longitudinal].
 * @property horizontal módulo da aceleração no plano horizontal, disponível mesmo sem calibração.
 * @property vertical positivo para cima, já sem a gravidade.
 */
data class GForce(
    val longitudinal: Double?,
    val lateral: Double?,
    val horizontal: Double,
    val vertical: Double,
)
