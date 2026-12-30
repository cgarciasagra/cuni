package com.memoriaos.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon as AndroidIcon
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import com.memoriaos.R
import com.memoriaos.graph
import com.memoriaos.ui.theme.Brand

/** Una funcionalidad explicada: qué hace, cómo se usa (frases de ejemplo) y, si aplica, un botón para activarla. */
private class Feature(
    val title: String,
    val body: String,
    val examples: List<String> = emptyList(),
    val res: Int? = null,
    val vector: ImageVector? = null,
    val actionLabel: String? = null,
    val action: (MainActivity.() -> Unit)? = null,
)

private val features = listOf(
    Feature("Siempre atenta, graba cuando se lo pedís",
        "Cuni está siempre atenta a su nombre, pero no guarda lo que se habla alrededor. Para guardar una charla, una clase o una consulta médica decí «Cuni, grabá esta charla» (o tocá Grabar) y para terminar «Cuni, listo». Si te olvidás, se corta sola tras 10 minutos sin voces. Lo que hablás con ella, tus recordatorios y tus notas quedan siempre. Si preferís que guarde todo sola: Ajustes › Privacidad.",
        listOf("Cuni, grabá esta charla", "Cuni, listo"),
        res = R.drawable.ic_wave),
    Feature("“Recordame…” con tu voz",
        "Decilo en voz alta y listo: Cuni reconoce tu voz y lo anota en el momento. A la hora SUENA COMO UNA ALARMA (aunque el teléfono esté en silencio), enciende la pantalla con el motivo y te lo dice en voz alta. Tocás «Listo» o «Posponer 10 min». Si preferís sólo una notificación, se cambia en Ajustes.",
        listOf("Cuni, recordame mañana a las 10 llamar al plomero", "Cuni, recordame en 20 minutos sacar la ropa", "Haceme acordar el viernes de pagar la luz", "Cuni, recordame el 15 de marzo el turno del dentista"),
        res = R.drawable.ic_mic),
    Feature("“Escuchá a mamá”: guardar a una persona",
        "Decí «Ahora vas a escuchar a mamá» (o «Guardá todo lo de la abuela») y Cuni graba todo lo que diga, aunque vos no hables, y lo guarda en la Bóveda con su audio original. Además aprende su voz: las próximas veces que hablen, la reconoce sola y también guarda la charla. Cuando terminen, decí «Listo, Cuni». Para deshacerlo: «Dejá de guardar a mamá».",
        listOf("Cuni, ahora vas a escuchar a mamá", "Cuni, guardá todo lo de la abuela Rosa", "Listo, Cuni", "Cuni, dejá de guardar a mamá"),
        vector = Icons.Outlined.Favorite, actionLabel = "Guardar a alguien", action = { showGuide.value = false; dialog.value = "persona" }),
    Feature("Siempre empezá con «Cuni»",
        "Para que nada de lo que digas en una charla se tome como una orden, todo lo que le pidas empieza con su nombre: «Cuni, recordame…», «Cuni, ¿qué hora es?». Si se te escapa la x («Memoriacs»), también entiende. «Memoria» sola, no (es una palabra común).",
        listOf("Cuni, recordame mañana a las 10 llamar al plomero", "Cuni, ¿qué hora es?", "Listo, Cuni"), res = R.drawable.ic_mic),
    Feature("Hora, clima y tu día",
        "«Cuni, ¿qué hora es?», «¿cómo va a estar el tiempo mañana?», «¿cuánto falta para el viernes?». Cada mañana (o al decir «Cuni, buen día») te cuenta la hora, el clima, tus rutinas y pendientes, a quién ves y qué preguntarle. El clima usa tu ubicación aproximada (redondeada a ~1 km).",
        listOf("Cuni, buen día", "Cuni, ¿llueve mañana?", "Cuni, ¿cuánto falta para Navidad?"), res = R.drawable.ic_wave),
    Feature("Rutinas y «¿ya lo hice?»",
        "«Cuni, recordame todos los días a las 9 tomar la pastilla» suena como alarma cada día. Cuando dudes: «Cuni, ¿ya tomé la pastilla hoy?» y te dice si la marcaste y a qué hora. También «de lunes a viernes», «los martes y jueves», «cada noche».",
        listOf("Cuni, recordame todos los días a las 9 tomar la pastilla", "Cuni, ¿ya tomé la pastilla hoy?", "Cuni, recordame de lunes a viernes a las 8 sacar la basura"), res = R.drawable.ic_wave),
    Feature("Cosas, lugares y datos sueltos",
        "«Cuni, dejé el pasaporte en el cajón del escritorio» → «¿dónde está el pasaporte?». «Cuni, estacioné acá» → «¿dónde estacioné?» y te abre el mapa. «Cuni, acordate que el de la ferretería se llama Carlos» → «¿cómo se llama el de la ferretería?».",
        listOf("Cuni, dejé el pasaporte en el cajón del escritorio", "Cuni, estacioné acá", "Cuni, ¿dónde estacioné?", "Cuni, acordate que el de la ferretería se llama Carlos"),
        res = R.drawable.ic_shield),
    Feature("Perdí el hilo · ¿Qué hice ayer?",
        "Si te quedás en blanco en medio de una frase: «Cuni, ¿qué estaba diciendo?» y te repite lo último que dijiste (sólo en la memoria del teléfono, se borra a los 10 minutos). «Cuni, ¿qué hice ayer?» te cuenta con quién hablaste, qué anotaste y qué hiciste.",
        listOf("Cuni, ¿qué estaba diciendo?", "Cuni, ¿qué hice ayer?", "Cuni, ¿qué hice el martes?"), res = R.drawable.ic_forum),
    Feature("Entrená tu memoria",
        "Un repaso de un minuto con lo que guardaste de tu gente: cómo se llaman sus hijos, cuándo cumplen, dónde trabajan. Lo que recordás vuelve cada vez menos; lo que olvidás, al día siguiente. Está en Inicio.",
        vector = Icons.Outlined.Favorite, actionLabel = "Empezar el repaso", action = { showGuide.value = false; showReview.value = true }),
    Feature("“Tomé la pastilla”: ¿lo hice o no?",
        "Contale a Cuni lo que hiciste (\"tomé la pastilla\", \"cerré la puerta con llave\", \"apagué el gas\") y queda anotado con la hora, aunque lo digas de pasada. Cuando dudes, preguntale y te dice a qué hora fue. Si la frase no es clara (\"ya tomé la pastilla\" sin tono de pregunta), no anota nada: prefiere preguntarte antes que equivocarse. Y te llama por tu nombre (decile «Cuni, me llamo …» o cargalo en Ajustes).",
        listOf("Cuni, tomé la pastilla", "Cuni, no me acuerdo si tomé la pastilla", "Cuni, ¿cerré la puerta?", "Cuni, me llamo Carlos"),
        res = R.drawable.ic_shield),
    Feature("Hablar con Cuni (sin palabra clave)",
        "Tocá el botón grande «Hablar con Cuni» en Inicio, el de los ajustes rápidos (bajá la barra de arriba y agregá «Hablar con Cuni») o mantené apretado el ícono de la app. Hablás y te entiende el reconocedor de Google del teléfono. Es la forma más segura: funciona aunque no te haya escuchado decir «Cuni».",
        listOf("¿Tomé la pastilla?", "Recordame mañana a las 9 llamar a Laura", "¿Qué hora es?"), res = R.drawable.ic_mic),
    Feature("Cuidado: ayuda, llamadas y avisos",
        "Con una persona de confianza cargada (Ajustes › Cuidado): «Cuni, ayuda» o «Cuni, llamá a mi hija» la llama después de preguntarte. En una ayuda, además le manda un SMS con la dirección, el mapa y los datos que cargues: le llega aunque no pueda atender, y si te movés le manda el nuevo lugar. También podés pedir una ambulancia (107), los bomberos (100) o el 911: Cuni te deja el número puesto y sólo falta tocar «llamar», porque Android no permite que una app llame sola a emergencias. Si lo activás, Cuni te lee los mensajes que llegan y, si no confirmás una pastilla o no te escucha en todo el día, primero te pregunta si estás bien y, si no contestás en 15 minutos, le manda un SMS a esa persona. Con «Cuni, estoy bien» no avisa.",
        listOf("Cuni, ayuda", "Cuni, llamá a una ambulancia", "Cuni, llamá a Laura", "Cuni, estoy bien"), res = R.drawable.ic_shield,
        actionLabel = "Configurar", action = { showGuide.value = false; tab.value = "ajustes" }),
    Feature("“Cuni, charlemos”: compañía",
        "Una charla cálida cuando la pedís: pregunta por tu día, se acuerda de lo que le contás en la charla y te anima con ideas simples (llamar a alguien querido, salir a caminar, recordar algo lindo). No es una psicóloga: si aparece una angustia fuerte, te ofrece ayuda profesional real (línea 135) y llamar a tu persona de confianza. Necesita internet y Cloudflare; viaja sólo lo que hablás en la charla. Para terminar: «chau, Cuni».",
        listOf("Cuni, charlemos", "Cuni, me siento sola", "Chau, Cuni"), vector = Icons.Outlined.Favorite),
    Feature("WhatsApp y mails en tu memoria",
        "Con «Acceso a notificaciones» (Ajustes → WhatsApp y mails) guardo los mensajes que te llegan por WhatsApp y los mails, con quién y cuándo. Si conectás la carpeta de audios, transcribo los audios y sé de quién es cada uno. Para tener un chat entero (tus mensajes también): en WhatsApp, Exportar chat → Cuni. Todo queda en el teléfono y se busca igual que una charla: «¿qué me dijo Juan de los planos?». Lo que te prometan por escrito aparece en Pendientes.",
        listOf("Cuni, ¿qué me dijo Juan de los planos?", "Cuni, ¿qué hablamos con Laura?", "Compartir un audio de WhatsApp → Cuni"),
        res = R.drawable.ic_forum, actionLabel = "Activar", action = { showGuide.value = false; tab.value = "ajustes" }),
    Feature("“Cuni, …”: preguntale en voz alta",
        "Decí «Cuni» y tu pregunta: te contesta en voz alta, sin tocar el teléfono. Después de contestar suena un «tin» y te sigue escuchando: seguí la charla sin repetir «Cuni» («¿y dónde nació?»). Se termina sola si te quedás callado, o con «gracias». Si preguntás por una charla («¿qué hablamos con Juan ayer?»), te pregunta si querés un resumen o lo que dijo cada uno: respondés sin repetir «Cuni». También sabe cultura general («¿qué edad tiene…?», «¿quién es…?») buscando en Wikipedia: a internet sale sólo la pregunta, nunca tus charlas (se apaga en Ajustes).",
        listOf("Cuni, ¿qué hablamos con Juan ayer?", "Lo que dijo cada uno", "Cuni, ¿qué edad tiene Meryl Streep?", "Cuni, ¿quién es Ricardo Darín?", "Cuni, ¿qué tengo hoy?"),
        res = R.drawable.ic_wave),
    Feature("WhatsApp y mail por voz",
        "Decí «Mandale un WhatsApp a Juan diciendo que llego tarde» y te dejo el mensaje escrito: tocás la notificación, se abre WhatsApp en el chat de Juan y lo enviás. El último toque siempre es tuyo, así nunca sale nada por error. Si me dejás leer tus contactos, abro directo el chat correcto.",
        listOf("Cuni, mandale un WhatsApp a Juan diciendo que llego tarde", "Cuni, mandale un mail a Laura que mañana le paso el informe", "Cuni, escribile a Pedro por WhatsApp que ya salgo"),
        res = R.drawable.ic_send, actionLabel = "Preparar un mensaje", action = { showGuide.value = false; dialog.value = "mensaje" }),
    Feature("Siempre sabés cuánto falta",
        "Mientras transcribe una charla ves una barra con el porcentaje y el tiempo que falta, en Inicio y en la notificación. La estimación aprende de la velocidad real de tu teléfono.",
        res = R.drawable.ic_wave),
    Feature("Recordatorios por situación",
        "No todo tiene hora: tu cabeza recuerda “cuando vea a Juan”. Cuni también. Salta cuando nombrás a esa persona al saludarla, en el aviso previo de tu calendario, o al llegar o salir de casa (marcá tu Wi-Fi en Ajustes).",
        listOf("Cuni, recordame cuando vea a Juan que le devuelva el libro", "Cuando llegue a casa recordame sacar la carne del freezer", "Cuni, recordame cuando salga de casa llevar el paraguas", "La próxima vez que hable con mi vieja, preguntale por la receta"),
        vector = Icons.Outlined.Person),
    Feature("Se acuerda de lo que te cuentan",
        "Si alguien te dice “el jueves tengo la entrevista”, Cuni lo registra y después te sugiere preguntarle cómo le fue: al saludarla, antes de verla o en el cierre del día. Lo que hacen las personas que “se acuerdan de todo”.",
        vector = Icons.Outlined.Favorite),
    Feature("Cierre del día",
        "A la noche, un minuto para vaciar la cabeza: qué vence mañana, quién te debe algo (con el mensaje para recordárselo ya escrito, listo para WhatsApp), a quién ves mañana y qué tener presente. Lo podés escuchar en voz alta.",
        vector = Icons.Outlined.CheckCircle, actionLabel = "Ver mi cierre de hoy", action = { showGuide.value = false; showNightReview.value = true }),
    Feature("Nota rápida",
        "Si estás en un lugar con ruido, tocá el botón “Nota rápida” o el acceso en el panel de ajustes rápidos y dictá. Funciona igual que “recordame”.",
        res = R.drawable.ic_mic, actionLabel = "Agregar al panel rápido", action = { addQuickTile() }),
    Feature("Antes de ver a alguien",
        "Pedile un resumen de la última charla con esa persona: de qué hablaron, qué le debés, qué te debe y una pregunta para arrancar. Si el encuentro está en tu calendario, te llega solo 30 minutos antes.",
        listOf("Hoy me junto con Juan, haceme un resumen", "¿Qué le debo a Ana?"),
        vector = Icons.Outlined.Person, actionLabel = "Activar avisos con el calendario",
        action = { permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR)) }),
    Feature("Preguntale a tu memoria",
        "Escribí o dictá preguntas en Inicio. Te responde con lo que realmente se dijo, con fecha. Si la charla recién terminó, la transcribe en el momento y te contesta en unos segundos.",
        listOf("¿Qué dije?", "¿Qué dije sobre el presupuesto?", "¿Qué me dijo Juan sobre el auto?", "¿Dónde dejé las llaves?", "¿Qué tengo hoy?"),
        vector = Icons.Outlined.Search),
    Feature("Pendientes en los dos sentidos",
        "Detecta lo que prometiste (“te paso el presupuesto mañana”) y lo que te prometieron. Lo dudoso espera tu confirmación; lo que no confirmes en una semana se archiva solo.",
        vector = Icons.Outlined.CheckCircle),
    Feature("Calendario automático",
        "Lo que tiene día y hora claros se agenda solo en un calendario aparte llamado “Cuni”, con otro color y la frase original. Lo podés ocultar o borrar de una.",
        vector = Icons.Outlined.DateRange, actionLabel = "Activar calendario automático", action = {
            permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
            graph.settings.autoCalendar = true
            toast("Calendario automático activado")
        }),
    Feature("Grabar esta charla",
        "Para el médico, una clase o una reunión donde casi no hablás: tocá “Grabar esta charla” (en Inicio o en la notificación) y guarda todo durante una hora, aunque no hables.",
        vector = Icons.Outlined.Star),
    Feature("Charlas, texto y audio",
        "Cada charla queda con resumen y transcripción tipo chat. Tocá una frase para escucharla tal cual. Al terminar te pregunta si conservás el audio; el texto siempre queda.",
        res = R.drawable.ic_forum),
    Feature("Resumen del día",
        "Una notificación a la mañana con lo que tenés y a quién ves, y otra a la noche con lo que quedó para confirmar. Nada más: sin interrupciones.",
        vector = Icons.Outlined.Notifications),
    Feature("Bóveda familiar",
        "Grabá historias y voces de tu familia con preguntas guiadas. Se guardan verificadas y podés respaldarlas cifradas en Drive, una SD o tu PC.",
        vector = Icons.Outlined.Favorite),
    Feature("Privacidad y borrado",
        "Por defecto todo se procesa en tu teléfono. Si activás la transcripción por internet, sólo el audio de tus charlas viaja a tu cuenta de Groq o de Cloudflare para pasarse a texto. Modo privado con un toque, y borrás una frase, un audio, una charla, una persona o las últimas 24 horas cuando quieras.",
        vector = Icons.Outlined.Lock),
)

private val tips = listOf(
    "Llevá el teléfono a la vista o en un bolsillo abierto: te reconoce mejor.",
    "Cargalo de noche: ahí transcribe las charlas del día sin gastar batería.",
    "En Ajustes, tocá “Que Android no cierre Cuni” para que no se detenga sola.",
)

internal fun MainActivity.addQuickTile() {
    if (Build.VERSION.SDK_INT >= 33) {
        runCatching {
            getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(this, QuickNoteTileService::class.java), "Nota Cuni",
                AndroidIcon.createWithResource(this, R.drawable.ic_notification), mainExecutor) { }
        }.onFailure { toast("Agregalo a mano: bajá el panel, tocá el lápiz y arrastrá “Nota Cuni”.") }
    } else toast("Bajá el panel de ajustes rápidos, tocá el lápiz y arrastrá “Nota Cuni”.")
}

@Composable
internal fun MainActivity.GuideScreen(onClose: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.background) {
        LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                ScreenHeader("Todo lo que hace Cuni", "Una guía rápida. La encontrás siempre en Ajustes.",
                    trailing = { TextButton(onClick = { graph.tts.stop(); onClose() }) { Text("Cerrar") } })
            }
            item {
                // La guía completa leída en voz alta, función por función, con un ejemplo de cada una.
                var reading by remember { mutableStateOf<Job?>(null) }
                val scope = rememberCoroutineScope()
                DisposableEffect(Unit) { onDispose { reading?.cancel(); graph.tts.stop() } }
                FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    if (reading != null) { reading?.cancel(); reading = null; graph.tts.stop() }
                    else reading = scope.launch {
                        graph.tts.speakAndWait("Te cuento todo lo que puedo hacer. Podés cortar cuando quieras.")
                        for (f in features) {
                            graph.tts.speakAndWait(f.title.replace("“", "").replace("”", "") + ". " + f.body +
                                (f.examples.firstOrNull()?.let { " Por ejemplo: $it." } ?: ""))
                        }
                        reading = null
                    }
                }) { Text(if (reading != null) "⏹ Parar la lectura" else "🔊 Escuchar la guía en voz alta") }
            }
            items(features) { f ->
                MCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(f.res, f.vector)
                        Spacer(Modifier.width(12.dp))
                        Text(f.title, style = MaterialTheme.typography.titleMedium)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(f.body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (f.examples.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            f.examples.forEach { ex ->
                                Surface(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f), shape = MaterialTheme.shapes.small) {
                                    Text("“$ex”", style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic,
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp))
                                }
                            }
                        }
                    }
                    if (f.actionLabel != null && f.action != null) {
                        Spacer(Modifier.height(10.dp))
                        FilledTonalButton(onClick = { f.action.invoke(this@GuideScreen) }) { Text(f.actionLabel) }
                    }
                }
            }
            item {
                SectionLabel("Consejos")
                MCard(color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)) {
                    tips.forEach { Text("•  $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 4.dp)) }
                }
            }
            item {
                Spacer(Modifier.height(8.dp))
                Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("¡Entendido!") }
                Text("Lo que escucha queda en tu teléfono. Las excepciones son la transcripción por internet y la inteligencia artificial, si las activás.",
                    style = MaterialTheme.typography.bodySmall, color = Brand.Paused, modifier = Modifier.padding(top = 12.dp))
            }
        }
    }
}
