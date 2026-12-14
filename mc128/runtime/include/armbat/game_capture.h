#pragma once

#include <cstdint>
#include <string>

namespace armbat {

class A32Machine;
class GuestArena;

// A máquina cujo cache de tradução precisa esquecer o trecho quando um alvo é
// reescrito. Sem isto o patch só vale para blocos ainda não traduzidos: o
// Dynarmic pode continuar executando o prólogo antigo já em cache.
void SetGameCaptureMachine(A32Machine* machine);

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
// Layout ARM do bloco de captura (56 bytes, 16 alinhado):
//
//   +0   e92d400f   push {r0-r3, lr}       ; 16 bytes: SP 8 alinhado
//   +4   e59f1024   ldr  r1, [pc, #36]    ; literal em +48
//   +8   e5810000   str  r0, [r1]         ; a captura
//   +12  e59f1020   ldr  r1, [pc, #32]    ; literal em +52
//   +16  e5912000   ldr  r2, [r1]
//   +20  e2822001   add  r2, r2, #1       ; contador de chamadas
//   +24  e5812000   str  r2, [r1]
//   +28  e8bd400f   pop  {r0-r3, lr}
//   +32  <instrução 1 do alvo>
//   +36  <instrução 2 do alvo>
//   +40  e59ff000   ldr  pc, [pc, #0]     ; salto absoluto de volta
//   +44  <alvo + 8>
//   +48  <endereço da célula do this>
//   +52  <endereço do contador>
//
// As duas instruções copiadas são as mesmas que o patch sobrescreve: sem elas o
// prólogo do alvo roda a menos e a função começa com um registrador errado.
// No caminho Thumb o bloco é montado por StubBuilder, relocando o que lê o PC.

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
// imagem.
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

// Evento: desvia uma função só para guardar `this` (r0), o primeiro argumento
// (r1) e um contador. O host lê e chama o script no próximo tick; o guest não
// espera pelo JavaScript.
struct GameEventResult {
    bool ok = false;
    std::uint32_t stub = 0;
    std::uint32_t this_cell = 0;
    std::uint32_t arg_cell = 0;
    const char* reason = "";
};

// `arg_register` é o registrador que leva o argumento do evento (1 na maioria;
// 4 quando o alvo é um trecho no meio de `useItem`, onde o item já está em r4).
GameEventResult InstallGameEvent(GuestArena& arena, void* image_base, std::uint32_t target,
                                 const std::string& name, unsigned arg_register = 1);

// Lê a última chamada do evento. `count` é o contador bruto do stub (começa em
// 0 e só cresce). `arg2` é o r2 do momento da chamada. Devolve false quando o
// evento não está instalado.
bool ReadGameEvent(const std::string& name, std::uint32_t* self, std::uint32_t* arg,
                   std::uint64_t* count, std::uint32_t* arg2 = nullptr);

// Contador de ticks do stub de captura do jogador (uma chamada de
// `LocalPlayer::normalTick` por tick), separado dos eventos.
std::uint64_t GameCaptureTicks();

// Ponte para o script: posição do jogador, `this+0x88` (Entity::getPos é
// `adds r0,#0x88; bx lr` em 1.2.8). Devolve false antes da primeira captura.
bool PlayerPosition(float out[3]);

// Comandos de bloco: são executados dentro do stub do `normalTick`, na thread
// do guest. O host escreve os argumentos, levanta a bandeira e espera a resposta
// (um tick, no máximo). O JS chama isso de forma síncrona.
bool InstallModCommands(GuestArena& arena, void* image_base, std::uint32_t get_block_id,
                        std::uint32_t get_data, std::uint32_t set_block);
bool ModGetBlock(int x, int y, int z, int* value);
bool ModSetBlock(int x, int y, int z, int id, int meta);

// Ações do jogador executadas no mesmo ponto seguro do `normalTick`: o host
// escolhe a função (já resolvida no mapa), passa um inteiro e o guest chama com
// o `this` do jogador. Serve para sprint/sneak (`bool` em r1) e para o
// modificador de FOV (`float` passado em r1 neste build, não em s0).
//
// `ModPostPlayerAction` não espera: se o tick anterior ainda não consumiu, a
// chamada é descartada e o chamador tenta de novo no próximo quadro.
bool ModPostPlayerAction(std::uint32_t function, int argument, std::uint32_t this_value = 0);

// Rotação do jogador, lida e escrita nos campos que `Entity::setRot` grava
// (`this+0xb8` yaw, `this+0xbc` pitch, vistos no desmonte do 1.2.8). É a mesma
// rotação que a câmera usa: escrever aqui vira a câmera sem chamar o guest, e
// Rotação do jogador: `Vec2` (x=pitch em +0xb8, y=yaw em +0xbc). Dois stores
// alinhados de 32 bits são tudo o que o freelook precisa no caminho
// do toque. Devolve false antes da captura do LocalPlayer.
bool PlayerLook(float* yaw, float* pitch);
bool ModSetPlayerLook(float yaw, float pitch);

// Terceira pessoa do freelook: usa o Options* capturado pelo evento "options" e
// chama `Options::setPlayerViewPerspective` no tick do jogador.
bool ModSetPerspective(int perspective);

// Câmera livre do freelook: desvia `LevelRendererPlayer::setupCamera` e, só
// enquanto `active`, troca a rotação do jogador pela de (yaw, pitch) durante o
// cálculo da câmera. O corpo não gira e andar segue a cabeça.
bool InstallFreelookCamera(GuestArena& arena, void* image_base, std::uint32_t setup_camera,
                           std::uint32_t player_cell);
bool SetFreelookCamera(bool active, float yaw, float pitch);

// Troca a perspectiva do jogo pelo Options achado em `LevelRendererPlayer+0xb4c`,
// validado com o getter antes de chamar o setter.
bool ModSetFreelookPerspective(int perspective);

// Endereço da célula onde o stub de captura guarda o `this` (0 se não existe).
std::uint32_t CapturedCell(const std::string& name);

// Variante síncrona, para leituras pontuais (contagem de efeitos). Devolve
// false se o tick não respondeu em 250 ms.
bool ModCallPlayer(std::uint32_t function, int argument, int* result);

// Quantidade de efeitos ativos lida direto do vetor `Mob+0xf38` (16 bytes por
// efeito). Não chama o guest: é leitura de memória, segura no ticker do HUD.
bool PlayerEffectCount(int* count);

// O float da última chamada, ou NaN enquanto o jogo não chamou.
float CapturedFloat(const std::string& name);
bool HasCapturedFloat(const std::string& name);

// O inteiro da última chamada, ou -1 enquanto o jogo não chamou.
int CapturedInt(const std::string& name);

// Quantos stubs estão instalados e quantos já capturaram algo (para o log de
// abertura do painel, não por frame).
std::string GameCaptureReport();

// O que o HUD e o diagnóstico enxergam. `reads` soma os contadores que os
// próprios stubs incrementam no guest -- é o que prova que o jogo está
// chamando o alvo, e não que a célula nasceu com um valor. `since_last_tick_ms`
// é há quanto tempo nenhum contador muda; um valor grande significa "sem tick",
// não "vida zero".
struct GameCaptureStatus {
    std::size_t stubs = 0;
    std::size_t probes = 0;
    std::size_t captured = 0;
    std::uint64_t reads = 0;
    std::uint64_t since_last_tick_ms = 0;
    std::string last_error;
};

GameCaptureStatus QueryGameCaptureStatus();

// Devolve todo alvo ao prólogo original, solta o código/células e esquece o
// estado. Chamar duas vezes é seguro: não sobra patch órfão para o próximo
// ciclo do jogo no mesmo processo.
void ClearGameCaptures();

}  // namespace armbat
