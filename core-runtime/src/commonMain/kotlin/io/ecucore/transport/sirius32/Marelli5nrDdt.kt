package io.ecucore.transport.sirius32

import io.ecucore.EcuLiveData
import io.ecucore.transport.DtcCode
import io.ecucore.transport.DtcStatus
import io.ecucore.transport.decodeDtc
import kotlin.math.roundToInt

/**
 * Magneti Marelli 5NR (perfil DDT `5NR_motD4_X06_BVR,_76,_65`): fala o mesmo KWP2000 Renault no
 * endereço 7A e também responde `21 80`, mas os trames `21 Ax` têm outro conteúdo. As falhas vêm
 * em `17 FF 00` e a limpeza é só `14 FF 00`, na sessão `10 C0`.
 */
object Marelli5nrDdt {
    fun matches(program: String?): Boolean = program == "0024" || program == "0025"

    private const val PRESENT_BIT = 0x20

    private val NAMES = mapOf(
        0x1001 to "Sensor de temperatura da água", 0x1002 to "Sensor de temperatura do ar",
        0x1004 to "Sensor de pressão do coletor (MAP)", 0x1007 to "Sensor de rotação",
        0x100A to "Pedal do acelerador, pista 1", 0x100B to "Pedal do acelerador, pista 2",
        0x100F to "Tensão de referência do sensor de pressão do coletor",
        0x1010 to "Tensão de referência do potenciômetro da borboleta (TBI)",
        0x1011 to "Sensor de velocidade", 0x1012 to "Sinal de detonação",
        0x1013 to "Comando do relé principal", 0x1017 to "Relé do eletroventilador 1",
        0x1018 to "Relé do eletroventilador 2", 0x101A to "Comando do ar-condicionado",
        0x101D to "Luz de injeção (OBD)", 0x101E to "Luz de superaquecimento",
        0x101F to "Luz de defeito da injeção", 0x1028 to "Interruptor do freio",
        0x1029 to "Interruptor da embreagem", 0x102A to "Tensão da bateria",
        0x102C to "Comando do piloto automático", 0x102D to "Comando do limitador de velocidade",
        0x102E to "Injetor 1", 0x102F to "Injetor 2", 0x1030 to "Injetor 3", 0x1031 to "Injetor 4",
        0x1037 to "Sinal de consumo de combustível", 0x103B to "Falha de combustão em todos os cilindros",
        0x103E to "Imobilizador", 0x103F to "Central de injeção",
        0x1041 to "Potenciômetro 2 da borboleta (TBI)", 0x1042 to "Coletor de admissão",
        0x1044 to "Sinal da sonda lambda antes do catalisador", 0x1046 to "Sinal da sonda lambda depois do catalisador",
        0x1048 to "Regulação da mistura", 0x104A to "Função antidetonação",
        0x104B to "Bobina dos cilindros 1 e 4", 0x104C to "Bobina dos cilindros 2 e 3",
        0x1051 to "Direção assistida", 0x1053 to "Válvula de purga do canister",
        0x1054 to "Aquecimento da sonda antes do catalisador", 0x1056 to "Aquecimento da sonda depois do catalisador",
        0x1058 to "Informação de rotação do motor", 0x105A to "Sistema de combustível",
        0x105B to "Sonda lambda", 0x105C to "Catalisador", 0x105D to "Relé da bomba de combustível",
        0x105E to "Falha de combustão no cilindro 1", 0x105F to "Falha de combustão no cilindro 2",
        0x1060 to "Falha de combustão no cilindro 3", 0x1061 to "Falha de combustão no cilindro 4",
        0x1066 to "Alimentação dos atuadores", 0x106B to "Sensor de pressão do ar-condicionado",
        0x106C to "Comando da borboleta motorizada (TBI)", 0x106F to "Luz de defeito grave",
        0x1070 to "Falha na rede CAN", 0x1074 to "Memória RAM da central", 0x1075 to "Memória ROM da central",
        0x1077 to "Um dos dois contatos do freio", 0x1078 to "Os dois contatos do freio",
        0x1079 to "Comandos do piloto/limitador no volante", 0x107A to "Botão liga/desliga do piloto/limitador",
        0x107B to "Controle de trajetória", 0x107C to "Memória permanente da central",
        0x107D to "Controle de posição da borboleta (TBI)", 0x107E to "Aprendizado da borboleta (TBI)",
        0x107F to "Coerência do ar de admissão", 0x1082 to "Dados incoerentes do câmbio automático",
        0x108E to "Reinício de segurança 2", 0x108F to "Reinício de segurança 3", 0xD070 to "Falha na rede do veículo",
    )

    /** Tipo de defeito: igual para falha presente (`6x`/`Ex`) e memorizada (`4x`/`Cx`). */
    private val SYMPTOMS = mapOf(
        0x41 to "circuito aberto", 0x42 to "curto à massa", 0x43 to "curto ao +bateria",
        0x44 to "no batente mínimo", 0x45 to "no batente máximo", 0x46 to "sinal incoerente",
        0x47 to "sem sinal", 0x48 to "abaixo do limite", 0x49 to "acima do limite",
        0x4A to "sempre em nível baixo", 0x4B to "sempre em nível alto", 0x4C to "linhas em curto",
        0x4D to "defeito interno da central", 0xC0 to "circuito aberto ou curto ao +bateria",
        0xC1 to "circuito aberto ou curto à massa", 0xC2 to "sinal com interferência",
        0xC3 to "sinal atrasado", 0xC4 to "sem comunicação", 0xC5 to "componente danificado",
        0xC6 to "condição incorreta", 0xC7 to "problema mecânico", 0xCB to "travado fechado",
        0xCC to "travado aberto", 0xD7 to "fora da tolerância", 0xD8 to "limite não atingido",
        0xD9 to "adaptação no limite superior", 0xDA to "adaptação no limite inferior",
    )

    /** Decodifica `57 <n> (<código 2 bytes> <estado>)*`; null se não houver resposta positiva completa. */
    fun parseDtcList(line: String, withNames: Boolean): List<DtcCode>? {
        val bytes = Sirius32Ddt.parseBytes(line)
        if (bytes.size < 2 || bytes[0] != 0x57 || bytes.size < 2 + bytes[1] * 3) return null
        return bytes.drop(2).take(bytes[1] * 3).chunked(3).filter { it[0] != 0 || it[1] != 0 }.map { (hi, lo, state) ->
            val name = if (withNames) NAMES[(hi shl 8) or lo] else null
            val symptom = SYMPTOMS[state and PRESENT_BIT.inv()] ?: "estado ${hex2(state)}"
            DtcCode(
                code = decodeDtc(hi, lo),
                description = if (name != null) "$name ($symptom)" else symptom,
                status = if (state and PRESENT_BIT != 0) DtcStatus.PRESENT else DtcStatus.STORED,
            )
        }
    }

    /** Trame `21 A0` (entradas). Índices = byte do perfil menos 1. */
    fun liveData(a0: List<Int>): EcuLiveData? {
        if (a0.size < 19) return null
        val rpm = (((a0[7] shl 8) or a0[8]) * 0.25).roundToInt()
        val o2Up = a0[17] * 0.0196
        val throttle = a0[14] * 0.47
        return EcuLiveData(
            secl = 0,
            rpm = rpm.coerceIn(0, 12000),
            coolantTemp = a0[11] - 40,
            intakeTemp = a0[12] - 40,
            mapPressure = (a0[16] * 1.57).roundToInt().coerceIn(0, 255),
            tps = (throttle * 100.0 / 84.0).roundToInt().coerceIn(0, 100),
            batteryVoltage = a0[9] * 0.1,
            advance = 0,
            // Sonda comum (narrowband) só indica rica/pobre: não há lambda para mostrar.
            o2 = 0,
            engineStatus = if (rpm > 0) 0x01 else 0x00,
            sparkStatus = if (rpm > 0) 0x01 else 0x00,
            candidateSpeedKph = a0[13],
            candidateThrottleAngleDeg = throttle,
            o2UpstreamVolts = o2Up,
            o2DownstreamVolts = a0[18] * 0.0196,
            unavailableChannels = setOf("advance", "o2"),
        )
    }
}
