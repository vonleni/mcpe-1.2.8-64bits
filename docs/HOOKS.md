# Hooks no jogo: mapa de símbolos e desvio

O container interpõe **imports** (tudo que o jogo pede ao sistema passa pelo
HLE). Chamar `Mob::getHealth` ou ler o HUD do próprio jogo é outro problema:
são funções internas do `libminecraftpe.so`.

O binário do 1.2.8 **não é stripped**: 6.543 funções têm nome. O mapa é gerado
por `tools/symbols/export_from_elf.py` (ELF → JSON) e embarcado como asset.

## O contrato

`imagem + deslocamento`, amarrado a uma versão:

```json
{ "module": "libminecraftpe.so", "version": "1.2.8.0",
  "hooks": { "_ZNK3Mob9getHealthEv": "0x19711d4" } }
```

`GuestNatives.loadHooks(path, versao)` confere a versão contra a instalada e
responde endereço por nome. Versão diferente não carrega nada — melhor um mod a
menos do que um salto para o meio de uma instrução.

## O desvio

O alvo recebe 8 bytes e o resto do corpo original é reconstruído num stub:

```
alvo:   ldr.w pc,[pc,#0]     ; F8DF F000
alvo+4: .word stub|1         ; literal (Thumb)
```

O stub mora numa página reservada em `0xE0000000` (queda por página livre),
fora da imagem — por isso a volta é **salto absoluto** (`ldr.w pc,[pc,#0]` +
literal): `b.w` alcança ±16 MB e `b` ARM ±32 MB, e a distância aqui é ~1,1 GB.

Sequência do stub de captura:

```
push {r0-r7, r12, lr}   ; 10 palavras = 40 B: alinhamento de 8 preservado
ldr  r1,[pc,#…]         ; célula
str  r0,[r1]            ; this
pop  {r0-r7, r12, lr}
<corpo deslocado>       ; instruções do prólogo, com PC relocado
ldr  pc,[pc,#0]
.word alvo+8|1
```

Regras que o gerador garante, e que não se afrouxam:

- prólogo com desvio de 16 ou 32 bits (`b`, `b.w`, `bl`, `tbb`, `tbh`) é recusado;
- `ldr`/`ldr.w`/`adr` PC-relativo é relocado para `movw`/`movt`, nunca copiado;
- alvo com `alvo ≡ 2 (mod 4)` é recusado (o literal cairia no meio da instrução);
- várias sondas no mesmo alvo encadeiam: cada uma tem bloco e células próprias e
  cai na anterior, e o literal do patch aponta para a mais nova.

## Sondas de valor

`InstallValueProbe` instala um stub que chama a função com o `this` capturado e
guarda o retorno (float em `vstr`, int em `str`). É o caminho que ainda não está
estável: chamar função do jogo com um `this` que talvez não seja `LocalPlayer`
derruba o app. A captura de instância sozinha é estável.

## Estado verificado

- mapa carrega no aparelho: `lenix: mapa de símbolos 1.2.8.0 -> 6543 funções`;
- captura armada e mundo carregando por 70 s sem falha de instrução;
- sonda com chamada: **não confiável** (ver `docs/PLAN-LENIX-MAKO.md`, S13–S16).
