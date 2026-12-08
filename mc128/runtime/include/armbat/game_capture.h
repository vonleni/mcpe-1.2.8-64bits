#pragma once

#include <cstdint>
#include <string>

namespace armbat {

class GuestArena;

// Captura do `this` de um método do jogo.
//
// O mapa de símbolos dá o endereço de `Mob::getHealth`, mas a função precisa do
// objeto. O binário não exporta `getLocalPlayer`, então o ponteiro só aparece
// dentro do próprio jogo: quem chama o método tem o objeto em r0, e é ali que se
// lê. O jeito de estar ali sem parar o jogo é desviar o começo da função para um
// stub de guest que copia r0 para uma célula nossa e devolve o controle ao
// prólogo original.
//
// O stub não chama o HLE: um `svc` aqui obrigaria o tratador a mexer no PC, e um
// erro de duas instruções nesse caminho aparece como "unhandled SVC" no meio do
// tick do jogo. Ele escreve direto numa célula de memória do guest, que o host
// lê quando quer -- o custo por chamada são três instruções, sem lock e sem
// syscall.
//
// Layout do bloco (48 bytes, 16 alinhado):
//
//   +0   e92d400f   push {r0-r3, lr}
//   +4   e59f1014   ldr  r1, [pc, #20]    ; literal em +32
//   +8   e5810000   str  r0, [r1]         ; a captura
//   +12  e8bd400f   pop  {r0-r3, lr}
//   +16  <instrução 1 do alvo>
//   +20  <instrução 2 do alvo>
//   +24  ea......   b    alvo + 8         ; segue a função no terceiro comando
//   +28  e1a00000   nop
//   +32  <endereço da célula>
//
// As duas instruções copiadas são as mesmas que o patch sobrescreve: sem elas o
// prólogo do alvo roda a menos e a função começa com um registrador errado.

struct GameCaptureResult {
    bool ok = false;
    std::uint32_t stub = 0;
    std::uint32_t cell = 0;
    std::uint32_t displaced[2] = {0, 0};
    // Motivo da recusa, já em português e pronto para o log.
    const char* reason = "";
};

// Reserva a página de código e a de células. Página de código é RX, página de
// células é RW: um `str` do stub numa página somente-leitura derrubaria o jogo
// dentro do tick.
bool PrepareGameCaptures(GuestArena& arena);

// Desvia `target` (endereço de guest, já resolvido pelo mapa) para um stub que
// guarda r0 e continua no prólogo original. `image_base` é o ponteiro de host da
// imagem, o mesmo que PatchGameHook recebe.
GameCaptureResult InstallGameCapture(GuestArena& arena, void* image_base,
                                     std::uint32_t target, const std::string& name);

// O último r0 capturado, ou 0 antes da primeira chamada do jogo.
std::uint32_t CapturedThis(const std::string& name);

// Sonda de valor: além de guardar o `this`, chama uma função do jogo com ele e
// guarda o retorno float. É o que transforma "tenho o ponteiro" em "tenho a
// vida": `Mob::getHealth` devolve float em s0, e nada garante que ele seja
// chamado no mesmo tick em que o HUD desenha, então o stub chama na thread do
// jogo e o painel lê a célula.
//
//   push {r0-r4, lr}      ; 24 bytes: mantém o SP alinhado para a chamada
//   ldr  r1, =this_cell
//   str  r0, [r1]
//   ldr  r4, =getHealth
//   blx  r4                ; r0 já é o `this`
//   ldr  r2, =value_cell
//   vstr s0, [r2]          ; float de retorno
//   pop  {r0-r4, lr}
//   <prólogo original copiado>
//   b    alvo + 8
struct GameProbeResult {
    bool ok = false;
    std::uint32_t stub = 0;
    std::uint32_t this_cell = 0;
    std::uint32_t value_cell = 0;
    const char* reason = "";
};

// `float_result` escolhe a instrução que guarda o retorno: `vstr s0` para
// funções que devolvem float (`getHealth`) e `str r0` para as que devolvem int
// (`getArmorValue`). Guardar r0 de uma função float grava lixo; guardar s0 de
// uma int idem.
GameProbeResult InstallValueProbe(GuestArena& arena, void* image_base,
                                  std::uint32_t tick_target, std::uint32_t function_target,
                                  const std::string& name, bool float_result = true);

// O float da última chamada, ou NaN enquanto o jogo não chamou.
float CapturedFloat(const std::string& name);
bool HasCapturedFloat(const std::string& name);

// O inteiro da última chamada, ou -1 enquanto o jogo não chamou.
int CapturedInt(const std::string& name);

// Quantos stubs estão instalados e quantos já capturaram algo (para o log de
// abertura do painel, não por frame).
std::string GameCaptureReport();

void ClearGameCaptures();

}  // namespace armbat
