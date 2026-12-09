package dev.armbat

import android.animation.ValueAnimator
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import kotlin.math.min

/**
 * O vocabulário de movimento do Lenix, num lugar só.
 *
 * A tabela do `docs/PLAN-LENIX-UI.md` §7 vive aqui: durações, curvas e duas
 * operações prontas (a folha entrando e o conteúdo aparecendo em cascata).
 *
 * A regra que vale mais que a estética: **com movimento reduzido no sistema,
 * nada anima**. `ValueAnimator.areAnimatorsEnabled()` já responde por todas as
 * escalas de animação do Android (incluindo "remover animações" do
 * desenvolvedor); quando ele diz não, as durações viram zero e os deslocamentos
 * viram zero, então o estado final é idêntico e instantâneo.
 */
object LenixMotion {

    /** Toque e seleção: 90 ms. */
    const val tap = 90L

    /** Troca de estado: 120 ms. */
    const val fast = 120L

    /** Padrão: 180 ms. */
    const val base = 180L

    /** Entrada da folha: 240 ms. */
    const val sheetOpen = 240L

    /** Saída da folha: 180 ms. */
    const val sheetClose = 180L

    /** Cascata entre itens da lista, e o atraso entre um e outro. */
    const val stagger = 30L
    const val staggerStep = 160L

    /** Curva de entrada e saída do sistema (Material "standard"). */
    val standard: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** Curva de saída rápida. */
    val exit: Interpolator = PathInterpolator(0.4f, 0f, 1f, 1f)

    /** Curva de entrada com folga. */
    val enter: Interpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)

    /** Movimento ligado? Respeita a acessibilidade do sistema. */
    fun enabled(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled()
        } else {
            true
        }

    /** Duração efetiva: zero quando o movimento está reduzido. */
    fun duration(milliseconds: Long): Long = if (enabled()) milliseconds else 0L

    /** Deslocamento efetivo: zero quando o movimento está reduzido. */
    fun shift(pixels: Float): Float = if (enabled()) pixels else 0f

    /**
     * Faz os primeiros itens do contêiner entrarem em cascata.
     *
     * A cascata para no sexto item de propósito: numa lista longa, o último
     * cartão entrando meio segundo depois não informa nada, só atrasa a leitura.
     * O resto já está visível.
     */
    fun reveal(container: ViewGroup, rise: Float) {
        if (!enabled()) {
            return
        }
        val count = min(container.childCount, 6)
        for (index in 0 until count) {
            val child = container.getChildAt(index)
            child.alpha = 0f
            child.translationY = rise
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(staggerStep)
                .setStartDelay(index * stagger)
                .setInterpolator(enter)
                .start()
        }
    }

    /** Traz a folha do lado para o centro, com o fade junto. */
    fun sheetIn(view: View, fromPixels: Float) {
        view.animate().cancel()
        view.alpha = 0f
        view.translationX = fromPixels
        view.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(duration(sheetOpen))
            .setInterpolator(standard)
            .start()
    }

    /** Devolve a folha para o lado, com o fade junto. */
    fun sheetOut(view: View, toPixels: Float, after: () -> Unit) {
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationX(if (enabled()) toPixels else 0f)
            .setDuration(duration(sheetClose))
            .setInterpolator(exit)
            .withEndAction(after)
            .start()
    }
}
