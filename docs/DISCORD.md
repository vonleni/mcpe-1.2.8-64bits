# Anúncio de changelog no Discord

Cada release publicada vira uma mensagem no Discord com o changelog, os commits
desde a tag anterior e o volume de mudanças.

## Como funciona

`.github/workflows/discord-changelog.yml` roda em quatro situações:

| Evento | O que publica |
|---|---|
| **push na `main`** | cada mudança: título = sha + mensagem do commit, lista dos commits do push, `arquivos · +linhas / -linhas`, branch e autor |
| `release: published` | anúncio da versão com as notas da release e os commits desde a tag anterior |
| `push` de tag `v*` | o mesmo anúncio de versão, para quem tagueia sem criar release |
| `workflow_dispatch` | manual, com um campo `tag` opcional |

Cores: **azul** para push, **verde** para versão. A menção opcional
(`DISCORD_MENTION`) só é aplicada em anúncio de versão, para um push rotineiro
não pingar o canal.

Limites do Discord respeitados: título ≤ 250, descrição ≤ 4000 (com aviso de
continuação), até 3 campos, `allowed_mentions` vazio por padrão.

## Configurar

1. Crie o webhook no canal do Discord (Integrações → Webhooks → Copiar URL).
2. Grave como secret do repositório:

   ```bash
   gh secret set DISCORD_WEBHOOK --body "https://discord.com/api/webhooks/…"
   ```

3. Opcional: mencionar um cargo/pessoa em cada anúncio.

   ```bash
   gh secret set DISCORD_MENTION --body "<@&123456789012345678>"
   ```

   Sem esse secret, a mensagem sai com `allowed_mentions` vazio — nenhum ping
   acidental.

## Testar

```bash
gh workflow run "Discord changelog"
gh run list --workflow=discord-changelog.yml --limit 1
```

Para anunciar uma tag específica:

```bash
gh workflow run "Discord changelog" -f tag=v0.1.0
```

## Limites do Discord respeitados

| Campo | Limite | Tratamento |
|---|---|---|
| título do embed | 256 | cortado em 250 |
| descrição | 4096 | cortado em 4000 com aviso de continuação |
| campos | 25 | usamos no máximo 2 |
| conteúdo | 2000 | só a menção opcional |

Se o webhook responder diferente de `2xx`, o job falha com o corpo da resposta —
o que aparece direto no resumo da Action.
