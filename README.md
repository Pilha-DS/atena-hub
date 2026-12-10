# Atena Hub

Servidor de **fallback pela internet** das ferramentas do Atena. O caminho
preferencial entre aparelhos na mesma rede é o [Atena Sync](https://github.com/Pilha-DS/atena-sync)
(daemon local + LAN). O hub continua útil quando não há peer local: guarda e
sincroniza as notas do Jotter e serve leitura para outras ferramentas.

Os clients são **local-first**: a nota nasce e vive no SQLite do aparelho. O
hub (ou a réplica do Atena Sync) é só convergência — se estiver desligado, o
app continua funcionando e sincroniza quando voltar.

- Kotlin + [Ktor](https://ktor.io) + SQLite (um único container, um volume)
- **Contas multiusuário** com token por aparelho (o token master legado vira o
  usuário `owner`), isolamento por conta e cadastro controlado ou público
- **Streams universais** (Protocolo v1 em [`PROTOCOL.md`](https://github.com/Pilha-DS/Atena-Connections/blob/main/PROTOCOL.md)):
  um snapshot opaco por `(app_id, atena_id)`, com revisão, LWW, 409 e blobs
- Conflito resolvido por **LWW** (`updatedTime` do cliente vence)
- Notas criptografadas trafegam e ficam armazenadas **apenas como ciphertext**
- **Armazenamento universal**: coleções de documentos e arquivos para qualquer
  app novo, sem endpoint novo e sem republicar o servidor
- Nada de telemetria, nada de terceiros

O nome antigo (`jotter-server`) continua aceito: o hub reaproveita o banco
`jotter-server.db` que já existir e lê as variáveis `JOTTER_*`, então subir a
versão 2.0.0 não muda nada para os apps que já estão sincronizando.

---

## Subir com Docker

```bash
cd atena-hub
docker compose up -d --build
docker compose logs -f atena-hub
```

No log aparece o token na primeira subida:

```
================================================================
 Atena Hub 3.0.0 listening on 0.0.0.0:8080
 data file: /data/jotter-server.db
 tools: jotter 2.5.0, agenda 0.2.0
 store: universal (records + files), no release needed for a new app

 hub token (treat it like a password):
   3791a9b5ad4a45c7bb45534cbaa67a9c

 clients: server URL = http://<this-machine>:8080
 admin screen: /admin (login "admin", password from ADMIN_PASSWORD)
================================================================
```

O token fica gravado no banco (`/data/atena-hub.db` ou, num servidor que já
existia, `/data/jotter-server.db`), então ele não muda a cada restart. Para
fixar o seu, crie um `.env` (veja `.env.example`):

```bash
ATENA_TOKEN=meu-token-secreto
```

Se a porta 8080 já estiver em uso na máquina, publique em outra:

```bash
ATENA_HOST_PORT=8090 docker compose up -d --build
```

(Para não repetir isso, coloque `ATENA_HOST_PORT=8090` no `.env`.)

Depois abra `http://IP-DA-MAQUINA:8080` para confirmar que está no ar.

### Nos apps

Em **Configurações → Sincronização**, só existem dois campos:

| Campo | Exemplo |
| --- | --- |
| Servidor | `notas.exemplo.com` ou `192.168.0.10:8090` |
| Token | o que apareceu no log |

Pode colar com ou sem `https://` / `http://`:

- **domínio** sem esquema → o app assume `https://` (é o caso normal atrás de
  um reverse proxy com TLS);
- **IP privado** (`192.168.x`, `10.x`, `172.16–31.x`, `localhost`) → assume
  `http://`.

Ao tocar em **Conectar**, o app valida URL + token contra o servidor
(`/api/v1/ping`) **antes de salvar**. Deu certo? ele pede um nome para o
aparelho — já vem preenchido com o modelo do celular ou o hostname do
computador — e sincroniza na hora. Deu errado? mostra o motivo e nada é salvo.

Depois disso a sincronização é automática: mudança local sobe em ~4 s e o app
busca novidades a cada 5 minutos. Não há mais um botão de "ligar/desligar".

Para acompanhar quem está sincronizando (e criar um token por aparelho), defina
o login da tela de administração no `.env`:

```bash
ADMIN_USER=admin
ADMIN_PASSWORD=uma-senha-boa
```

e abra `http://SEU-SERVIDOR/admin`. O painel tem uma tela por assunto (visão
geral, contas, dispositivos, atividade, streams, armazenamento e tokens) e é
onde ficam os tokens. Sem essas duas variáveis a tela não existe (responde 404).

> **Celular e Linux na mesma rede:** use o IP da máquina que roda o container
> (`hostname -I`), não `localhost`. `localhost` no celular é o próprio celular.

## Contas e streams universais (Protocolo v1)

O caminho novo é **aditivo**: `/api/v1/sync`, `/api/v1/tools/agenda/*`,
`/api/v1/store/*` e `/api/v1/blobs/*` continuam iguais. Quem quer o contrato
universal usa `/api/v1/auth/*` e `/api/v1/apps/*`; a especificação canônica
(identidade, envelope, erros, limites e os modos Hub/Sync/ambos) está em
[`PROTOCOL.md`](https://github.com/Pilha-DS/Atena-Connections/blob/main/PROTOCOL.md).

### Contas

| Rota | Efeito |
| --- | --- |
| `GET /api/v1/auth/mode` | modo de cadastro (`controlled`/`public`) e senha mínima |
| `POST /api/v1/auth/login` | `{username,password,label}` → token novo daquele aparelho |
| `POST /api/v1/auth/register` | cadastro aberto **só** enquanto o cadastro público estiver aberto (veja `/admin/cadastro`); senão 403 |
| `POST /api/v1/auth/logout` | revoga o token da requisição |
| `GET /api/v1/me` | conta do token + resumo dos streams |
| `GET` / `POST /signup` | o mesmo cadastro em HTML, para quem abre o servidor no navegador (403 com o cadastro fechado) |
| `GET` / `POST /entrar` | login da conta no navegador; grava o cookie de sessão de `/conta` |
| `GET /conta` (+ `/aparelhos`, `/tokens`, `/apps`) | a área do dono da conta: aparelhos presentes, tokens e snapshots |
| `GET /sair` | encerra a sessão do navegador (o token do app continua válido) |

- No primeiro boot o hub cria o usuário `owner` e vincula o token master a ele.
  Os apps antigos continuam funcionando: o mesmo Bearer agora resolve um
  `user_id`.
- O cadastro público é uma **chave liga/desliga em runtime**, em
  `/admin/cadastro`: o operador abre e fecha na hora, sem reiniciar nada. Aberto,
  o botão **Criar conta** aparece na página inicial e leva a `/signup` (mesmo
  limite do `POST /api/v1/auth/register`); fechado, só o `/admin` cria contas.
  A decisão fica gravada no banco (`meta.signup_mode`). `ATENA_SIGNUP` define
  apenas o valor do **primeiro boot** — depois disso, reiniciar o container não
  reabre nem fecha o cadastro.
- Senha com PBKDF2-HMAC-SHA256 (600.000 iterações, sal por conta); o token tem
  256 bits e o banco guarda só o SHA-256 dele. O segredo aparece uma vez.
- Login limitado a 8 tentativas/min por IP+usuário e cadastro a 5/min por IP
  (429). Conta desativada responde 403; senha errada responde 401.

### Streams

| Rota | Efeito |
| --- | --- |
| `GET /api/v1/apps` | streams da conta autenticada |
| `GET /api/v1/apps/{app_id}/{atena_id}` | snapshot atual (`ETag`; `If-None-Match` → 304) |
| `POST /api/v1/apps/{app_id}/{atena_id}` | push do snapshot |
| `DELETE /api/v1/apps/{app_id}/{atena_id}` | tombstone (um push mais novo ressuscita) |
| `PUT`/`GET`/`HEAD`/`DELETE` `/api/v1/apps/{app_id}/{atena_id}/blobs/{nome}` | arquivos do stream |

```bash
curl -s -X POST http://IP:8080/api/v1/apps/com.fossify.calendar/atena_7f3a9c \
  -H "Authorization: Bearer $USER_TOKEN" -H "Content-Type: application/json" \
  -d '{"contract":"com.fossify.calendar/events@1","updatedAt":1730000000000,
       "baseRevision":42,"originDeviceId":"android-1","data":{"events":[]}}'
```

- `revision` é monotônica **por stream**; o push vence quando o `updatedAt` é
  maior. Quando perde, responde 200 com o snapshot do servidor para o cliente
  convergir na mesma rodada.
- `baseRevision` diferente da revisão atual → **409** com o snapshot vencedor;
  `force: true` ignora a checagem.
- Stream de outra conta responde **404**, não 403, para não revelar que existe.
- `data` é JSON opaco e o hub **vê o conteúdo em claro**: quem precisa de
  confidencialidade criptografa dentro do próprio contrato.
- Blobs são escopados por stream e usam a mesma deduplicação por conteúdo;
  tetos em `ATENA_MAX_SNAPSHOT_KB` e `ATENA_MAX_BLOB_MB`.

### Variáveis de ambiente

| Variável | Padrão | Para que serve |
| --- | --- | --- |
| `ATENA_PORT` | `8080` | Porta de escuta |
| `ATENA_HOST` | `0.0.0.0` | Endereço de bind |
| `ATENA_HOST_PORT` | `8080` | Porta publicada no host pelo Docker (mude se 8080 estiver ocupada) |
| `ATENA_DATA_DIR` | `/data` | Diretório do banco SQLite |
| `ATENA_TOKEN` | gerado | Token fixo (sobrepõe o do banco) |
| `ATENA_PUBLIC_URL` | vazio | Só um texto de ajuda na página inicial |
| `ADMIN_USER` | vazio | Usuário da tela `/admin` (junto com `ADMIN_PASSWORD` a habilita) |
| `ADMIN_PASSWORD` | vazio | Senha da tela `/admin` |
| `ATENA_MAX_RECORD_KB` | `512` | Tamanho máximo de um registro do store universal |
| `ATENA_MAX_BLOB_MB` | `256` | Tamanho máximo de um arquivo enviado ao store |
| `ATENA_MAX_SNAPSHOT_KB` | `8192` | Tamanho máximo de um snapshot de stream universal |
| `ATENA_SIGNUP` | `controlled` | Valor **inicial** do cadastro público no primeiro boot; depois disso vale o interruptor de `/admin/cadastro` |
| `ATENA_PASSWORD_MIN` | `10` | Tamanho mínimo da senha de conta (6–256) |

Os nomes antigos (`JOTTER_PORT`, `JOTTER_HOST_PORT`, `JOTTER_DATA_DIR`,
`JOTTER_SERVER_TOKEN`, `JOTTER_PUBLIC_URL`) continuam funcionando. Os do admin
também aceitam o prefixo (`ATENA_ADMIN_USER`, `ATENA_ADMIN_PASSWORD`).

### Backup do servidor

Tudo está no volume `jotter-data` (o nome foi mantido de propósito: renomear
montaria um volume vazio e pareceria que as notas sumiram). Um dump consistente:

```bash
docker compose exec atena-hub sh -c 'cat /data/atena-hub.db' > atena-hub-backup.db
```

---

## Sua conta (`/conta`)

A mesma conta que os apps usam, vista pelo dono no navegador. O login é
usuário/senha da conta (não a credencial de administrador):

| Tela | Rota | O que mostra |
| --- | --- | --- |
| Resumo | `/conta` | quantos aparelhos estão presentes, tokens ativos, apps e volume guardado |
| Aparelhos | `/conta/aparelhos` | quem mandou presença nos últimos minutos: nome, id, endereço local e quando |
| Tokens | `/conta/tokens` | um token por aparelho; criar (o valor aparece uma vez) e revogar |
| Apps | `/conta/apps` | cada snapshot da conta: `app_id`, `atena_id`, contrato, revisão, tamanho e estado |

- A sessão é um cookie assinado (`atena_conta`), `HttpOnly`, `SameSite=Strict`,
  30 dias. A chave é derivada do hash da senha: redefinir a senha (aqui ou no
  `/admin`) encerra todas as sessões abertas.
- `/sair` descarta a sessão do navegador. **Não** revoga o token do app — para
  isso, use a tela Tokens.
- Uma conta só revoga os próprios tokens: o `POST` confere o dono antes de agir.
- `POST` de outra origem (`Sec-Fetch-Site: cross-site`) responde 403, e o login
  é limitado a 10 tentativas/min por IP.

## Administração (`/admin`)

HTML do servidor, sem JavaScript e sem cadastro no banco. O login vem de
`ADMIN_USER` e `ADMIN_PASSWORD`; se qualquer um dos dois faltar, `/admin`
responde **404** (não existe tela com senha vazia).

```bash
ADMIN_USER=admin ADMIN_PASSWORD=uma-senha-boa docker compose up -d
```

Duas formas de entrar, com a mesma credencial:

| Forma | Para quem | Como funciona |
| --- | --- | --- |
| `GET /admin/login` | navegador | formulário que grava um cookie assinado (HMAC-SHA256), `HttpOnly`, `SameSite=Strict`, 12 h, `Secure` quando o acesso é https |
| HTTP Basic | `curl`, scripts, atalhos antigos | `curl -u admin:senha https://servidor/admin` |

- Trocar `ADMIN_USER` ou `ADMIN_PASSWORD` invalida as sessões abertas: a chave do
  cookie é derivada das duas.
- A senha nunca fica no banco do hub; ela só existe no ambiente do servidor.
  Perdeu? Defina novos valores e rode `docker compose up -d` de novo.
- Login limitado a 8 tentativas/min por IP; `Secure` só é marcado quando o
  servidor realmente vê https (`X-Forwarded-Proto` do proxy).
- As telas não se recarregam sozinhas e não usam JavaScript: um link ou um
  formulário é a única forma de mudar o que está na tela.

O painel tem **uma tela por assunto**, com a navegação fixa à esquerda: nenhuma
tela empilha todas as outras. Em celular a navegação vira uma faixa no topo.

| Tela | Rota | O que mostra |
| --- | --- | --- |
| Visão geral | `/admin` | só os totais: contas, dispositivos, streams, tokens, conteúdo e armazenamento |
| Contas | `/admin/contas` | usuários do Protocolo v1 (papel, criação, estado, streams, tokens), com criar/desativar/redefinir senha |
| Cadastro | `/admin/cadastro` | interruptor do cadastro público: abrir/fechar na hora, sem reiniciar |
| Dispositivos | `/admin/dispositivos` | nome, id, IP, último sync (relativo e absoluto), último stream, enviados/baixados, volume, token e nº de rodadas |
| Atividade | `/admin/atividade` | uma linha por sync: quando, aparelho, stream (`notas`/`agenda`/`agenda-timers`/`store:namespace/coleção`), itens, bytes, IP e token |
| Streams | `/admin/streams` | cada `(app_id, atena_id)`: conta dona, contrato, revisão, tamanho, última escrita e tombstone |
| Armazenamento | `/admin/armazenamento` | cada namespace/coleção: registros, removidos, volume, cursor e última escrita |
| Tokens | `/admin/tokens` | tokens de conta (aparelho, prefixo mascarado, criação, último uso), com criar e revogar |
| Tokens de cliente | `/admin/tokens-clientes` | tokens de dispositivo do caminho legado, com escopo e revogação |

Cada formulário grava e **redireciona para a própria tela** (padrão
POST-redirect-GET): recarregar a página nunca reenvia o formulário, e o
resultado aparece como um aviso no topo. A única exceção é a criação de token,
que responde com uma tela de um assunto só — o segredo aparece **uma vez**.

### Tokens

- No caminho **legado** (`/api/v1/sync`, agenda, store, blobs) não existe conta:
  cada cliente recebe **um token de dispositivo** e o envia em
  `Authorization: Bearer <token>`. No caminho **universal** o token pertence a
  um usuário (veja acima) e isola os streams por conta.
- O token criado aparece completo só na resposta da criação. Depois disso a
  lista mostra apenas `abcd…wxyz`; se perder, revogue e crie outro.
- Revogar vale na hora: a próxima requisição daquele token recebe 401, sem
  restart e sem mexer nos outros aparelhos.
- O token do boot (`ATENA_TOKEN` ou o gerado) continua valendo e aparece na
  lista como **master** — é o que os apps já instalados usam.

### O que fica registrado

Uma linha por rodada de sync, na mesma transação que aplica a mudança: o painel
nunca mostra uma transferência que o servidor não gravou. Ficam guardados 30
dias (limpeza automática), só com: horário, token, id/nome do aparelho, IP,
stream, contagem de itens e bytes. **Nenhum conteúdo de nota ou link** é
registrado.

> **Use HTTPS.** Basic auth manda usuário e senha em Base64, que é apenas
> codificação. Em rede aberta, coloque o hub atrás de um reverse proxy com TLS
> (ou de um túnel). A página também responde `Cache-Control: no-store` e recusa
> `POST` de outra origem (`Sec-Fetch-Site: cross-site`).

---

## Como a sincronização funciona

Cada nota tem um `uuid` igual em todos os lugares. O servidor guarda ainda um
`sync_seq` global e crescente, usado como cursor.

Uma chamada `POST /api/v1/sync` faz **push e pull na mesma transação**:

1. **Push** — para cada nota enviada:
   - não existe no servidor → insere;
   - existe e `updatedTime` enviado **maior** → atualiza;
   - existe e `updatedTime` igual/menor → ignora (o servidor vence).
   - deleção definitiva → remove a linha e grava um *tombstone*.
2. **Pull** — devolve tudo com `sync_seq > cursor` (notas, tombstones e
   categorias) e o novo `cursor`.

Consequências práticas:

- editar nos dois lados: vence o `updatedTime` maior, e o perdedor já recebe a
  versão vencedora na resposta do próprio push;
- apagar no celular: o tombstone viaja e o Linux apaga também;
- editar no Linux uma nota que foi apagada no celular há mais tempo: a edição
  vence e a nota volta (edição mais nova que a deleção);
- apagar uma nota criada offline que nunca chegou ao servidor: o tombstone
  garante que ela não reapareça na próxima sincronização.

### Relógio

O LWW usa o relógio do aparelho. Se o relógio de um deles estiver muito
errado, ele pode "perder" edições. A resposta traz `serverTime` e o app avisa
quando a diferença passa de 5 minutos.

### Criptografia ponta a ponta

Uma nota com senha própria nunca chega ao servidor legível. O app grava
`title` e `content` vazios no SQLite, guarda só o salt + o payload AES-GCM em
`encrypted_content`, e é exatamente isso que viaja (e fica no servidor). O
servidor reforça a regra: se um cliente enviar `isEncrypted: true` com texto
solto, ele descarta o texto e persiste apenas o ciphertext. A senha nunca sai
do aparelho — nem no backup do servidor ela aparece.

### Limitações conhecidas

- **Uma instância atende vários usuários no caminho novo.** `/api/v1/apps/*`
  isola tudo pela conta do token; já `/api/v1/sync`, agenda, store e blobs
  legados continuam sendo **um conjunto único** por servidor (o token master
  pertence ao usuário `owner`). Para dois conjuntos legados totalmente
  separados, rode dois containers com volumes diferentes.
- **Exclusão de categoria não é propagada** (categorias são união de nomes). Uma
  categoria apagada num aparelho pode reaparecer se o outro ainda a tiver.
  Excluir a categoria no segundo aparelho resolve.
- Sem HTTPS embutido. Para expor fora da LAN, coloque atrás de um reverse proxy
  (Caddy, Traefik, Nginx) com TLS.

### Agenda

Os eventos da Agenda (Linux) usam o **mesmo contrato** em
`POST /api/v1/tools/agenda/sync`, com cursor próprio (`agenda_sync_seq`): um
cursor de notas nunca se confunde com um de eventos. O merge é LWW por
`updatedTime`, igual ao das notas — o servidor guarda a versão mais nova que
recebeu, e devolve a vencedora para quem perdeu.

O evento carrega `title`, `description`, `location`, `startTime`, `endTime`,
`allDay` e uma `color` opcional (`#RRGGBB`). Séries recorrentes não são
expandidas: cada ocorrência é uma linha, como no app.

Os **assuntos rápidos** (temporizadores curtos, tipo o relógio do celular) usam
`POST /api/v1/tools/agenda/timers/sync`, com **cursor próprio**
(`agenda_timers_sync_seq`) e o mesmo LWW por `updatedTime`. Só o fim da contagem
viaja: `{uuid, title, endTime, createdTime, updatedTime}`. Assim um timer criado
no celular toca no desktop no mesmo instante, e a duração (entrada do usuário)
não precisa ser sincronizada.

---

### Presença, rendezvous e relay

O `p2p_remote` do Atena Sync usa estas rotas para tentar um caminho **direto**
entre aparelhos de redes diferentes. Presença publica onde o aparelho está
(LAN, papel AP, capacidades) com TTL de 15–600 s; rendezvous troca o endereço
observado em até 120 s; e o relay guarda frames opacos de até 256 KiB (fila de
500, TTL de 300 s) quando o NAT impede o direto. Tudo é escopado pela conta do
token. O contrato completo está em [PROTOCOL.md](https://github.com/Pilha-DS/Atena-Connections/blob/main/PROTOCOL.md#10-presença-rendezvous-e-relay-hub).

## Armazenamento universal

Um app novo — lista de tarefas, cofre de senhas, galeria, save de jogo, qualquer
coisa — **não precisa de endpoint novo nem de uma nova versão do servidor**. Ele
escolhe um *namespace* (o nome do app) e usa uma das duas primitivas:

| Primitiva | Para quê | Rota |
| --- | --- | --- |
| **registros** | documentos pequenos: JSON, texto, configuração, estado | `/api/v1/store/{namespace}/{coleção}/...` |
| **arquivos** | bytes grandes: imagem, áudio, PDF, backup | `/api/v1/blobs/{namespace}/{nome}` |

O hub não interpreta o payload: um registro é uma string opaca e um arquivo é
um fluxo de bytes. É isso que permite um app novo existir só no cliente. Para
saber se o hub já tem essa camada, `GET /api/v1/ping` responde
`"universalStore": true`.

### Registros

| Método | Rota | Efeito |
| --- | --- | --- |
| `POST` | `/api/v1/store/{ns}/{coleção}/sync` | push + pull na mesma transação, com cursor da coleção |
| `GET` | `/api/v1/store/{ns}/{coleção}/records/{chave}` | um registro |
| `PUT` | `/api/v1/store/{ns}/{coleção}/records/{chave}` | grava o corpo como payload (relógio do servidor) |
| `GET` | `/api/v1/store` | descobre namespaces/coleções que já têm dados |

O `sync` segue o mesmo contrato das notas, porque é o mesmo problema: **LWW**
pelo `updatedTime`, *tombstones* para deleções e um cursor monotônico **por
`namespace/coleção`** (o cursor de `tarefas/items` nunca se mistura com o de
`jogo/saves`).

```bash
# enviar dois itens e receber o que mudou desde o cursor 0
curl -s -X POST http://IP:8080/api/v1/store/tarefas/items/sync \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{
    "cursor": 0,
    "deviceId": "celular-1",
    "deviceName": "Celular",
    "records": [
      { "key": "t1", "payload": "{\"titulo\":\"comprar pão\",\"feito\":false}",
        "createdTime": 1730000000000, "updatedTime": 1730000000000 }
    ],
    "deletions": []
  }'
```

Resposta (mesma forma da API de notas):

```json
{
  "cursor": 1,
  "serverTime": 1730000001234,
  "records": [
    { "key": "t1", "payload": "{\"titulo\":\"comprar pão\",\"feito\":false}",
      "createdTime": 1730000000000, "updatedTime": 1730000000000 }
  ],
  "deletions": []
}
```

- `payload` é devolvido **byte a byte**; o app decide se é JSON, texto ou base64.
- O `cursor` da resposta vai na próxima chamada; `0` baixa a coleção inteira.
- Versão mais velha é ignorada; deleção vira *tombstone* e viaja para os outros
  aparelhos. Editar algo apagado há mais tempo ressuscita o registro, como nas
  notas.
- Limite por registro: `ATENA_MAX_RECORD_KB` (padrão 512 KB). Acima disso, use
  arquivo.

### Arquivos

| Método | Rota | Efeito |
| --- | --- | --- |
| `PUT` | `/api/v1/blobs/{ns}/{nome}` | envia o corpo como arquivo; `Content-Type` é preservado |
| `GET` | `/api/v1/blobs/{ns}/{nome}` | baixa os bytes; `ETag` + `If-None-Match` devolvem **304** |
| `HEAD` | `/api/v1/blobs/{ns}/{nome}` | só metadados (tamanho, tipo, hash) |
| `DELETE` | `/api/v1/blobs/{ns}/{nome}` | marca como removido e libera os bytes |
| `GET` | `/api/v1/blobs?namespace={ns}&includeDeleted=1` | lista os metadados do namespace |

```bash
curl -s -X PUT http://IP:8080/api/v1/blobs/fotos/2026/ferias.jpg \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: image/jpeg" \
  --data-binary @ferias.jpg
```

- Os bytes ficam em `DATA_DIR/blobs/<2 primeiros do hash>/<sha256>`, fora do
  SQLite: o download é um *stream* do disco, sem carregar linha nem binário na
  memória.
- **Deduplicação real por conteúdo**: o mesmo arquivo enviado por dois apps (ou
  com dois nomes) ocupa um único arquivo. Apagar um nome não quebra o outro; os
  bytes só saem quando o último nome que aponta para eles some.
- O `hash` retornado é o SHA-256 e também é o `ETag`. Um cliente que já tem a
  versão baixada revalida com uma resposta 304 de poucos bytes.
- Arquivos removidos ficam na listagem como `deleted: true` (para o outro
  aparelho saber o que apagar); o conteúdo não é mais servido (404).
- Limite por arquivo: `ATENA_MAX_BLOB_MB` (padrão 256 MB).

### Namespaces e escopo dos tokens

Namespace e coleção são identificadores curtos (`[A-Za-z0-9][A-Za-z0-9._-]*`,
até 64 caracteres); a chave do registro é opaca (até 512). Nada é pré-cadastrado:
o primeiro `sync`/`PUT` de um namespace cria a coleção. O painel `/admin` passa
a listá-la em **Armazenamento universal**.

Cada token criado no `/admin` aceita um **escopo** opcional: lista separada por
vírgula de namespaces, com `*` no final para prefixo. Vazio = todos. Exemplo:
`fotos,notas*,tarefas`. Um token escopado recebe **403** em qualquer outro
namespace, inclusive na listagem e nos arquivos. O token do boot (master) nunca
é restringido.

### Por que não pesa na resposta

- O pull lê só a janela `sync_seq > cursor`, com índice composto
  `(namespace, collection, sync_seq)`; o payload não é lido fora dela.
- WAL já ligado, uma transação por rodada, sem parsing do payload no servidor.
- Arquivos não passam pelo SQLite e o download vai direto do disco; ETag evita
  baixar de novo o que não mudou; conteúdo repetido é gravado uma vez.
- Medido localmente (1 vCPU): 1.000 registros de ~100 B → push em ~0,27 s, pull
  completo em ~0,05 s, pull sem novidade em ~0,01 s; upload de 3 MB em ~0,12 s.

---

## API

Todas as rotas `/api/*` exigem `Authorization: Bearer <token>` (ou
`X-Jotter-Token: <token>`), exceto `/health`, `/api/v1/auth/mode`,
`/api/v1/auth/login` e `/api/v1/auth/register`.

| Método | Rota | Descrição |
| --- | --- | --- |
| `GET` | `/health` | Liveness, sem autenticação |
| `GET` | `/api/v1/ping` | Valida URL + token |
| `GET` | `/api/v1/auth/mode` | Modo de cadastro e senha mínima |
| `POST` | `/api/v1/auth/login` | Login → token novo do aparelho |
| `POST` | `/api/v1/auth/register` | Cadastro (só com o cadastro público aberto em `/admin/cadastro`) |
| `POST` | `/api/v1/auth/logout` | Revoga o token atual |
| `GET` | `/api/v1/me` | Conta do token + streams |
| `GET` | `/api/v1/apps` | Streams universais da conta |
| `GET` | `/api/v1/apps/{app_id}/{atena_id}` | Snapshot atual (ETag / 304) |
| `POST` | `/api/v1/apps/{app_id}/{atena_id}` | Push do snapshot (LWW / 409) |
| `DELETE` | `/api/v1/apps/{app_id}/{atena_id}` | Tombstone do stream |
| `PUT`/`GET`/`HEAD`/`DELETE` | `/api/v1/apps/{app_id}/{atena_id}/blobs/{nome}` | Arquivos do stream |
| `POST` | `/api/v1/sync` | Push + pull das notas |
| `GET` | `/api/v1/stats` | Contadores + aparelhos que já sincronizaram |
| `GET` | `/api/v1/tools` | Ferramentas que o hub publica (`jotter`, `agenda`) |
| `PUT`/`GET` | `/api/v1/presence` | Presença por conta: aparelho, LAN, papel AP, capacidades e TTL |
| `POST` | `/api/v1/rendezvous` | Oferta de caminho direto entre dois aparelhos da conta |
| `GET` | `/api/v1/rendezvous/{id}` | Lê a oferta e a resposta (TTL curto) |
| `POST` | `/api/v1/rendezvous/{id}/answer` | Destino responde onde pode ser alcançado |
| `POST` | `/api/v1/relay/{deviceId}` | Enfileira frame opaco (fallback quando o direto falha) |
| `GET` | `/api/v1/relay/{deviceId}` | Retira frames endereçados ao aparelho |
| `DELETE` | `/api/v1/relay/{deviceId}` | Confirma (ack) até um id |
| `WS` | `/api/v1/relayws?deviceId=&since=` | Acorda o aparelho no mesmo instante em que o frame é enfileirado |

O socket é um atalho, não a garantia: o `POST` grava na fila **antes** de
empurrar, então um socket que cai custa uma reconexão (que recebe o acumulado
desde o último `since`), nunca um comando perdido. O `GET` e o `DELETE`
continuam valendo — o cliente trata o que chega pelo socket exatamente como
trata o que viria do pull, e confirma pelo mesmo ack.

O `deviceId` vai na query, e não no caminho, porque o roteador do Ktor não
resolve `{param}` dentro de `webSocket(path)`.
| `GET` | `/api/v1/tools/jotter/notes` | Leitura das notas (busca por `q`, `category`, `limit`) |
| `GET` | `/api/v1/tools/jotter/notes/{uuid}` | Uma nota |
| `POST` | `/api/v1/tools/agenda/sync` | Push + pull dos eventos da Agenda |
| `POST` | `/api/v1/tools/agenda/timers/sync` | Push + pull dos assuntos rápidos (temporizadores) |
| `POST` | `/api/v1/store/{ns}/{coleção}/sync` | Push + pull de uma coleção genérica |
| `GET` | `/api/v1/store/{ns}/{coleção}/records/{chave}` | Um registro genérico |
| `PUT` | `/api/v1/store/{ns}/{coleção}/records/{chave}` | Grava um registro (corpo = payload) |
| `GET` | `/api/v1/store` | Namespaces/coleções existentes e seus cursores |
| `PUT` | `/api/v1/blobs/{ns}/{nome}` | Envia um arquivo (binário) |
| `GET` | `/api/v1/blobs/{ns}/{nome}` | Baixa um arquivo (ETag / 304) |
| `HEAD` | `/api/v1/blobs/{ns}/{nome}` | Metadados de um arquivo |
| `DELETE` | `/api/v1/blobs/{ns}/{nome}` | Remove um arquivo |
| `GET` | `/api/v1/blobs?namespace={ns}` | Lista metadados dos arquivos |
| `GET` | `/` | Página inicial curta: o que o hub é e como começar |
| `GET` | `/como-funciona`, `/ferramentas`, `/conectar`, `/protocolo`, `/sobre` | uma página por assunto, com o mesmo cabeçalho |
| `GET`/`POST` | `/signup` | Cadastro em HTML (403 com o cadastro público fechado) |
| `GET`/`POST` | `/entrar` | Login da conta no navegador; grava o cookie de `/conta` |
| `GET` | `/conta` | Resumo da conta autenticada |
| `GET` | `/conta/aparelhos` | Presença dos aparelhos da conta |
| `GET`/`POST` | `/conta/tokens` | Lista e cria tokens da conta (valor mostrado uma vez) |
| `POST` | `/conta/tokens/{id}/revogar` | Revoga um token da própria conta |
| `GET` | `/conta/apps` | Snapshots da conta |
| `GET` | `/sair` | Encerra a sessão do navegador |
| `GET` | `/admin` | Visão geral (cookie de sessão ou Basic auth de `ADMIN_USER`) |
| `GET`/`POST` | `/admin/login` | Formulário de entrada do painel; grava o cookie de sessão |
| `GET`/`POST` | `/admin/logout` | Encerra a sessão (cookie) ou pede as credenciais de novo (Basic) |
| `GET` | `/admin/contas` | Contas do Protocolo v1 e o formulário que cria uma |
| `GET` | `/admin/cadastro` | Interruptor do cadastro público e o estado atual |
| `POST` | `/admin/cadastro/abrir` \| `/fechar` | Abre ou fecha o cadastro na hora (grava no banco) |
| `POST` | `/admin/contas` | Cria uma conta (`username`, `password`) |
| `POST` | `/admin/contas/{id}/desativar` | Ativa/desativa uma conta |
| `POST` | `/admin/contas/{id}/senha` | Redefine a senha de uma conta |
| `GET` | `/admin/dispositivos` | Aparelhos, último sync e volume |
| `GET` | `/admin/atividade` | Últimas rodadas de sincronização |
| `GET` | `/admin/streams` | Snapshots do Protocolo v1, com a conta dona |
| `GET` | `/admin/armazenamento` | Coleções do armazenamento universal |
| `GET`/`POST` | `/admin/tokens` | Lista e cria tokens de conta (valor mostrado uma vez) |
| `POST` | `/admin/tokens/{id}/revogar` | Revoga um token de conta |
| `GET`/`POST` | `/admin/tokens-clientes` | Lista e cria tokens de dispositivo (legado) |
| `POST` | `/admin/tokens-clientes/{id}/revogar` | Revoga um token de dispositivo |

Exemplo:

```bash
curl -s -X POST http://IP:8080/api/v1/sync \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "cursor": 0,
    "deviceId": "instalacao-1",
    "deviceName": "Notebook",
    "notes": [{
      "uuid": "0f8fad5b-d9cb-469f-a165-70867728950e",
      "title": "Do celular",
      "content": "texto",
      "category": "trabalho",
      "createdTime": 1730000000000,
      "updatedTime": 1730000000000,
      "format": "text"
    }],
    "categories": ["trabalho"]
  }'
```

Resposta:

```json
{
  "cursor": 7,
  "serverTime": 1730000001234,
  "notes": [ { "uuid": "0f8fad5b-...", "title": "Do celular", "...": "..." } ],
  "deletions": [ { "uuid": "...", "deletedAt": 1730000000000 } ],
  "categories": ["trabalho"]
}
```

Envie o `cursor` recebido na próxima chamada para baixar só o que mudou.
`cursor: 0` baixa o conjunto inteiro.

### Leitura para outras ferramentas

`GET /api/v1/tools/jotter/notes` existe para quem só precisa **ler** as notas.
A escrita continua sendo exclusiva de `/api/v1/sync`, pelo app dono da nota —
um leitor nunca consegue corromper o estado local do Jotter.

| Parâmetro | Efeito |
| --- | --- |
| `q` | busca por texto; título vale 6, corpo 2 e categoria 1 por termo. Acentos são ignorados (`pao` acha "pão") |
| `category` | filtra por categoria exata |
| `limit` | quantas notas devolver (padrão 20, máximo 500) |
| `updatedAfter` | só notas alteradas depois desse timestamp |
| `includeTrashed` | `1` inclui a lixeira |

Notas criptografadas vêm com `isEncrypted: true` e **sem** `content`: a senha
nunca sai do aparelho, então o servidor não tem como abrir o conteúdo.

```bash
curl -s "http://IP:8080/api/v1/tools/jotter/notes?q=receita&limit=5" \
  -H "Authorization: Bearer $TOKEN"
```

### Desenvolvimento

```bash
cd atena-hub
./gradlew run                        # http://localhost:8080
ATENA_DATA_DIR=/tmp/atena ./gradlew run
./gradlew installDist                # binário em build/install/atena-hub
```

Testes manuais de ponta a ponta (auth, LWW, tombstone, criptografia) estão em
[`docs/e2e.sh`](docs/e2e.sh), mas dependem do servidor já rodando:

```bash
ATENA_TOKEN=e2e-test-token ATENA_PORT=8099 ATENA_DATA_DIR=/tmp/atena-e2e ./gradlew run &
BASE=http://127.0.0.1:8099 TOKEN=e2e-test-token bash docs/e2e.sh
```

## Licença

GNU GPL v3.0 — ver [`LICENSE`](LICENSE).
