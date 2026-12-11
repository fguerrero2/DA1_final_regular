# Evidencias de pruebas con los escenarios del mock

Pruebas de la aplicación con los 13 archivos de `escenarios/`, realizadas el 2026-12-11 en el emulador Android (`emulator-5554`) con la build Debug.

## Método

Para cada escenario:

1. Se copió `escenarios/<escenario>.json` sobre `app/src/main/assets/mock_config.json`.
2. Se recompiló (`./gradlew :app:assembleDebug`) y se instaló la app con `adb install -r`. La instalación reinicia el proceso, pero **conserva los datos de Room**, así que cada escenario parte de la flota que dejó el anterior.
3. Se abrió la app, que hace la carga inicial con la nueva configuración.
4. Se realizaron las acciones de la tabla y se guardaron las evidencias.

Al terminar se restauró el `mock_config.json` original (`NORMAL` / `ACCEPTED` / `PUBLIC`) y se verificó con `git diff` que quedó idéntico al de git. Luego se reinstaló la app con esa configuración y se borraron sus datos en el emulador.

No se usó `files/mock_config.json` (el archivo que escribe `cambiar-mock.ps1`): la configuración siempre salió del asset.

## Contenido de cada carpeta

| Archivo | Qué es |
|---|---|
| `N_<paso>.png` | Captura de pantalla del paso. |
| `N_<paso>.txt` | Textos visibles en pantalla, extraídos con `uiautomator`. Se toma alrededor de 1 s después de la captura, por lo que en los pasos "en curso" el `.txt` puede mostrar ya el resultado; la captura `.png` es la que muestra el estado "en curso". |
| `log_mock.txt` | Llamadas recibidas por el mock (log `RobotMock`): hora, método, ruta, número de llamada y modo. El contador se reinicia con cada proceso nuevo. |

Las antigüedades de telemetría que se ven en las capturas incluyen el tiempo que tardó la automatización entre pasos. Para las solicitudes se tocó "Actualizar" justo antes, para que la telemetría fuera reciente, y se filtró por ID en el buscador para ver un solo robot.

## Resumen

| # | Escenario (`escenarios/`) | Qué se prueba | Resultado |
|---|---|---|---|
| 01 | `normal.json` | Carga inicial, operador público y solicitud aceptada | ✅ |
| 02 | `operator_mock.json` | Operador desde el mock local | ✅ |
| 03 | `low_battery.json` | R01 con 10%: bloqueo por batería y filtro crítico | ✅ |
| 04 | `recovered.json` | R03 vuelve a IDLE: se puede solicitar | ✅ |
| 05 | `threshold.json` | R02 con exactamente 20%: no es crítico y se puede solicitar | ✅ |
| 06 | `working.json` | R01 en WORKING: bloqueo por estado | ✅ |
| 07 | `stale.json` | Telemetría de 60 s: bloqueo por antigüedad | ✅ |
| 08 | `custom.json` | Flota definida en el JSON | ✅ |
| 09 | `operation_rejected.json` | Rechazo explícito | ✅ |
| 10 | `operation_timeout.json` | Resultado desconocido y sin reenvío al rotar | ✅ |
| 11 | `http_error.json` | Error con datos almacenados y muerte del proceso | ✅ |
| 12 | `timeout.json` | Timeout de consulta con datos almacenados | ✅ |
| 13 | `empty.json` | Flota vacía confirmada, y error posterior | ✅ |
| 14 | `http_error.json` (datos borrados) | Error sin datos | ✅ |

Los 14 casos dieron el resultado esperado.

---

## 01 · `normal.json` — Flota inicial

Configuración: `fetchMode: NORMAL`, `operationMode: ACCEPTED`, `operatorSource: PUBLIC`. Se partió con los datos de la app borrados.

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | "Flota actualizada a las 23:01:54", "Robots: 3" | `1_carga_inicial.png` |
| 2 | Ver las tarjetas | R01 65% IDLE habilitado. R02 15%: "No se puede solicitar: batería 15% (se requiere 20% o más)." R03 ERROR: "estado ERROR (se requiere IDLE)." R02 y R03 marcados "CONDICIÓN CRÍTICA". | `2_robots.png` |
| 3 | Consultar operador | "HTTPS público: Leanne Graham (Bret)" | `3_operador_publico.png` |
| 4 | Actualizar y solicitar R01 | "Solicitud en curso: esperando respuesta del gateway.", botón "Solicitud en curso..." deshabilitado | `4_R01_en_curso.png` |
| 5 | Esperar la respuesta | "Aceptada: Solicitud aceptada por el gateway. La aceptación no confirma la ejecución física." | `4_R01_resultado.png` |

Log: un `GET /robots` en la carga inicial, otro al actualizar y un `POST /robots/R01/operations` por solicitud. El primer POST del log corresponde a un primer intento de captura que se descartó porque la telemetría ya superaba los 30 s cuando se tomó la evidencia; se repitió actualizando antes.

## 02 · `operator_mock.json` — Operador desde el mock

Configuración: `operatorSource: MOCK`.

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Consultar operador | "Mock local: Operador de laboratorio (demo)" | `1_operador_mock.png` |

Log: solo el `GET /robots` de la carga inicial. La consulta de operador no se contabiliza como consulta de flota, como indica el README del proyecto.

## 03 · `low_battery.json` — R01 baja al 10%

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | R01 10%, R02 15% y R03 ERROR, los tres bloqueados con su motivo | `1_robots.png` |
| 2 | Activar "Solo críticos" | "Robots críticos: 3 de 3" | `2_filtro_criticos.png` |

## 04 · `recovered.json` — R03 vuelve a IDLE

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | R01 10% y R02 15% bloqueados por batería; R03 80% IDLE habilitado | `1_robots.png` |
| 2 | Activar "Solo críticos" | "Robots críticos: 2 de 3" (R01 y R02; R03 dejó de ser crítico) | `2_filtro_criticos.png` |
| 3 | Actualizar y solicitar R03 | "Solicitud en curso" y luego "Aceptada… no confirma la ejecución física." | `3_R03_en_curso.png`, `3_R03_resultado.png` |

## 05 · `threshold.json` — R02 al 20%

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | R02 con 20% IDLE **habilitado** (20% cumple "mayor o igual a 20%"). Solo R03 bloqueado (ERROR). | `1_robots.png` |
| 2 | Activar "Solo críticos" | "Robots críticos: 1 de 3": solo R03 (20% no es "estrictamente inferior al 20%") | `2_filtro_criticos.png` |
| 3 | Actualizar y solicitar R02 | "Aceptada… no confirma la ejecución física." | `3_R02_en_curso.png`, `3_R02_resultado.png` |

## 06 · `working.json` — R01 trabajando

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | R01 65% WORKING: "No se puede solicitar: estado WORKING (se requiere IDLE)." | `1_robots.png` |

## 07 · `stale.json` — Telemetría de 60 s

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | Los tres robots bloqueados por "telemetría de 64.4 s (máximo 30 s)". R02 y R03 muestran además su otro motivo: los motivos se acumulan. | `1_robots.png` |

## 08 · `custom.json` — Flota definida en JSON

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | "Robots: 3" con los datos del JSON. Los sectores aparecen sin tilde ("Recepcion", "Deposito"), como están escritos en `custom.json`: confirma que la flota viene del archivo y no de los presets. | `1_robots.png` |

## 09 · `operation_rejected.json` — Rechazo explícito

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Actualizar y solicitar R01 | "Solicitud en curso: esperando respuesta del gateway." | `1_R01_en_curso.png` |
| 2 | Esperar la respuesta | "Rechazada explícitamente: Solicitud rechazada por el gateway." / "Última acción: R01: solicitud rechazada explícitamente." | `1_R01_resultado.png` |

## 10 · `operation_timeout.json` — Sin respuesta

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Actualizar y solicitar R01 | "Solicitud en curso…" | `1_R01_en_curso.png` |
| 2 | Esperar | "Resultado desconocido por falla de comunicación. No se reenvía automáticamente: verificar el estado del robot antes de volver a solicitar." | `1_R01_resultado.png` |
| 3 | Rotar a horizontal | El resultado desconocido se conserva | `2_rotado_horizontal.png` |
| 4 | Volver a vertical | El resultado desconocido se conserva | `3_vuelta_vertical.png` |

Log: **un solo POST**. Rotar no generó nuevas solicitudes. Además, el escenario siguiente (11) reinstaló la app, lo que reinició el proceso, y su log no tiene ningún POST: la solicitud desconocida no se reenvió al reiniciar.

## 11 · `http_error.json` — Error HTTP 503 con datos almacenados

Parte de la flota guardada por el escenario 10.

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | "Error de comunicación. Se muestran los datos almacenados de las 23:06:28." | `1_error_con_datos.png` |
| 2 | Ver las tarjetas | Se conservan los 3 robots de la última consulta exitosa | `2_robots_conservados.png` |
| 3 | `adb shell am force-stop` (muerte del proceso) y reabrir | Los mismos 3 robots y el mismo mensaje: los datos sobreviven aunque la siguiente consulta también falle | `3_reapertura_tras_muerte.png` |

Log: un `GET /robots` por cada proceso (el contador vuelve a #1 tras la muerte del proceso) y ningún POST.

## 12 · `timeout.json` — Timeout de consulta

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | "Error de comunicación. Se muestran los datos almacenados de las 23:06:28." con los 3 robots | `1_timeout_con_datos.png` |

## 13 · `empty.json` — Lista vacía (200)

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | "Flota vacía confirmada a las 23:07:27", "Robots: 0". La lista vacía válida reemplazó la flota guardada. | `1_flota_vacia_confirmada.png` |
| 2 | Cambiar a `http_error.json` y abrir | "Error de comunicación. Última flota confirmada vacía a las 23:07:27." | `2_error_tras_flota_vacia.png` |

## 14 · `http_error.json` con los datos borrados — Error sin datos

Se borraron los datos de la app (`adb shell pm clear`) y se abrió con `http_error.json`.

| Paso | Acción | Resultado observado | Evidencia |
|---|---|---|---|
| 1 | Abrir la app | "Error de comunicación. No hay datos almacenados.", "Robots: 0" | `1_error_sin_datos.png` |

---

## Cobertura de la consigna

| Punto | Requisito | Casos |
|---|---|---|
| 1 | Carga inicial única, consulta manual, configuración externa del mock | 01, 02, y todos los `log_mock.txt` |
| 1 | Consulta de operador pública y mock | 01, 02 |
| 2 | Flota vacía confirmada | 13 |
| 2 | Error sin datos | 14 |
| 2 | Error con datos almacenados | 11, 12, 13 |
| 2 | Datos conservados tras la muerte del proceso aunque la consulta falle | 11 |
| 3 | Filtro crítico (ERROR o batería < 20%) y caso límite del 20% | 03, 04, 05 |
| 4 | Bloqueo por estado, batería y antigüedad, con motivo | 01, 03, 05, 06, 07 |
| 4 | En curso, aceptada, rechazada y desconocida | 01, 04, 05, 09, 10 |
| 4 | Sin reenvío al rotar ni al reiniciar | 10, 11 |

No quedaron registrados en esta carpeta, pero sí se probaron antes y figuran en `resolucion.md`: el doble toque sobre "Solicitar operación" (un solo POST), la vuelta desde segundo plano con una solicitud en curso, la muerte del proceso durante una solicitud y el bloqueo automático cuando la telemetría supera los 30 s sin actualizar.
