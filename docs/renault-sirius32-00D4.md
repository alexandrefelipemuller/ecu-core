# Renault Clio 2005 - Siemens Sirius 32, programa 00D4

Capturas reais de UM carro (usuário do app 0.9.1, 28 e 29/12/2026), ELM327 v1.5 Bluetooth.
Quadros crus: `core-runtime/src/jvmTest/resources/captures/clio_2005_sirius32_00D4.csv`.
Código: `Sirius32DdtTransport`, `MapPlausibility`. O perfil disponível é o da EMS3132, que só serve em parte.

## Conexão
- Init lento (ATSP4 + ATSI) falha; init rápido (ATSP5 + ATFI) funciona. Endereço `7A`, sessão `10 C0`.
- `21 80` -> `6180820053915204303031820040024600D450000203E2FF0000` (programa nos bytes 17-18 = `00D4`).
- `17 FF 00` -> `57 00` (sem falhas).

## `61 A2` (bytes contados a partir de 1, incluindo `61 A2`)
| Byte | Conteúdo | Situação |
|---|---|---|
| 5, bit 7 | regulação de mistura ativa | coerente |
| 10-11 | RPM | plausível |
| 12 | MAP na EMS3132 | **sempre 0**, não informado |
| 13 | borboleta na EMS3132 | **sempre 0**, não informado |
| 14 / 15 | sonda antes / depois do catalisador, 9,76 mV/bit | plausível; `FF` = fim de escala com motor desligado |
| 16 / 17 | água / ar, 0,625 x - 40 °C | plausível |
| 18 | bateria, 0,032 x + 8 V | plausível |
| 19 | acompanha o byte 15 da `A4` (correção de mistura) | provável |
| 23-24 | provável posição da borboleta | **hipótese**, sem fim de escala |

Bytes 23-24: 32 motor desligado, 34 na lenta, ~45 a 2.500 rpm, 85 numa acelerada. Não são MAP: com o
motor desligado ele estaria perto de 100 kPa.

## `61 A4`
- 13-14 RPM; 16-17 tempo de injeção (4 µs/bit); 18 avanço (0,375 x - 23,625°): plausíveis.
- 15 correção de mistura: 128 = neutro (malha aberta). Escala em % desconhecida.

## Em aberto
- MAP: o perfil EMS3132 o traz também na `21 A9`, byte 6 (nunca capturada neste carro). O app a consulta e
  mostra o valor por HIPÓTESE; `MapPlausibility` o descarta se contradisser o motor desligado.
- Borboleta: o app ESTIMA o % pelo byte 23 (32 = fechada, 0,4°/bit, curso de 84°, escala da EMS3132).
  Falta o valor com o pedal no fundo; se ele não der ~100%, corrigir a escala.
- Coletar: "Teste de compatibilidade" com (1) ignição ligada, (2) pedal no fundo com motor desligado, (3) lenta.
