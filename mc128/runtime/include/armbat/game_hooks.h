#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace armbat {

// Endereços de funções internas do jogo, do jeito que um mapa de símbolos saiu
// do Ghidra.
//
// O `libminecraftpe.so` do 1.2.8 NÃO é stripped: o `.dynsym` traz 69.074 FUNC
// com nome, e é de lá que sai este mapa (tools/symbols/export_from_elf.py lê o
// ELF direto; Ghidra não é necessária). O que continua valendo é o contrato:
// "imagem + deslocamento", e o deslocamento vale para UMA versão do APK. Este arquivo carrega o mapa associado à versão e responde por
// nome; a checagem de versão é o que impede uma build nova de ser perfurada com
// deslocamentos de uma build velha -- ali o resultado seria um salto para o
// meio de qualquer instrução.
//
// Formato (tools/symbols/export_from_elf.py gera este arquivo):
//
//   {
//     "module": "libminecraftpe.so",
//     "version": "1.2.8.0",
//     "hooks": {
//       "Player::getHealth": "0x123456",
//       "Level::getPlayers": "0x234567"
//     }
//   }
//
// `version` é comparada com a versão do arquivo instalado (a mesma que o launcher
// já lê do APK). Sem mapa, ou com versão diferente, tudo devolve zero e o jogo
// segue sem hook nenhum.
std::size_t LoadGameHooks(const std::string& path, const std::string& installed_version);

// O endereço do guest para um nome, ou 0 quando o mapa não tem o nome.
std::uint32_t GameHookAddress(const std::string& name);

// Uma linha com o que foi carregado, para o log de início.
std::string GameHooksReport();

// As duas primeiras instruções de um alvo viram um salto para o stub:
//   ldr pc, [pc, #-4]   ; 0xE51FF004
//   .word <stub>
// As oito bytes originais ficam guardadas, porque desligar um mod tem de
// devolver o jogo ao estado de fábrica. `image_base` é o ponteiro de host da
// imagem (arena de 4 GB + endereço), não o endereço do guest: quem escreve é o
// host, e um ponteiro de guest aqui seria um endereço virtual qualquer.
bool PatchGameHook(void* image_base, std::uint32_t target, std::uint32_t stub);

// Devolve as oito bytes originais ao alvo.
bool UnpatchGameHook(void* image_base, std::uint32_t target);

void ClearGameHooks();

}  // namespace armbat
