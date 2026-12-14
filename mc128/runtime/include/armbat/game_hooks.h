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

// Versão que o mapa declara (vazia quando nenhum mapa foi aceito).
std::string GameHooksMapVersion();

// Motivo da última recusa de carga, pronto para o log; vazio quando o mapa
// entrou. A recusa é o que o painel mostra quando o hook não arma, e sem ela
// todo diagnóstico vira leitura de logcat.
std::string GameHooksLastError();

// O patch vive em game_capture.cpp: os stubs, as células e a restauração são
// uma coisa só. O par PatchGameHook/UnpatchGameHook daqui era uma segunda
// implementação, sem tratamento de erro e sem invalidação do JIT, e ninguém a
// chamava -- ficou para trás para não haver dois donos dos mesmos oito bytes.
void ClearGameHooks();

}  // namespace armbat
