#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace armbat {

// Endereços de funções internas do jogo, do jeito que um mapa de símbolos saiu
// do Ghidra.
//
// O build do Minecraft PE é stripped: não há .dynsym com Player::Entity, e o
// que o jogo importa do sistema passa pelo HLE, não pelo binário. Então o único
// endereço estável é "imagem + deslocamento", e o deslocamento vale para UMA
// versão do APK. Este arquivo carrega o mapa associado à versão e responde por
// nome; a checagem de versão é o que impede uma build nova de ser perfurada com
// deslocamentos de uma build velha -- ali o resultado seria um salto para o
// meio de qualquer instrução.
//
// Formato (tools/ghidra/export_symbols.py gera este arquivo):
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

void ClearGameHooks();

}  // namespace armbat
