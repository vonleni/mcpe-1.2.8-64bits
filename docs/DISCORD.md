# Anúncio de changelog no Discord

Cada release publicada vira uma mensagem no Discord com o changelog, os commits
desde a tag anterior e o volume de mudanças.

## Como funciona

`.github/workflows/discord-changelog.yml` roda em três situações:

| Evento | Quando |
|---|---|
| `release: published` / `edited` | ao publicar ou editar uma release no GitHub |
| `push` de tag `v*` | ao empurrar uma tag sem release |
| `workflow_dispatch` | manual, com um campo `tag` opcional |

O que a mensagem contém:

- **título**: a tag e o nome da release;
- **descrição**: as notas da release; se não houver, o GitHub gera as notas; se
  ainda assim faltar, a lista de commits desde a tag anterior (até 12);
- **campos**: número de commits e `arquivos · +linhas / -linhas` do diff;
- **rodapé**: `tag-anterior → tag` e a data.

Nada de token no repositório: a URL do webhook vive em **secret**.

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
