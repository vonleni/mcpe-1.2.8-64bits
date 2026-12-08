#pragma once

#include <cstdint>

namespace armbat {

// Amostrador de PC do guest: diz onde o JIT gasta o tempo, sem root e sem
// ferramenta externa.
//
// O `simpleperf` não perfila o container (o SELinux nega perf_event_open para o
// adb shell) e o perfil por import só enxerga a fronteira HLE -- não o código do
// guest rodando em blocos traduzidos, que é a maior parte do frame. O que sobra é
// amostrar o próprio JIT: com a contagem de ticks ligada e uma fatia curta, o
// controle volta ao host a cada poucos milhares de instruções, e o PC naquele
// instante é uma amostra de onde o tempo estava.
//
// Ligado por `debug.armbat.pcsample=1`. Desligado, nada disto custa nada: o
// caminho quente não chama nada daqui.
bool GuestProfilingEnabled();

// Uma amostra: o PC que o guest estava executando. Agrega num histograma por PC
// e, de tempos em tempos, registra no log o topo com o módulo e o símbolo.
void SampleGuestPc(std::uint32_t pc);

// Reservado para o relatório final de uma sessão de perfil: registra agora o
// topo do histograma.
void DumpGuestProfile(const char* why);

}  // namespace armbat
