package com.luizpaulo.estudiolive.studio

import android.content.Context
import com.luizpaulo.estudiolive.engine.Engine
import com.luizpaulo.estudiolive.model.Layer
import com.luizpaulo.estudiolive.model.linkKey
import com.luizpaulo.estudiolive.model.Scene
import com.luizpaulo.estudiolive.model.SceneStore
import com.luizpaulo.estudiolive.model.SourceType
import com.luizpaulo.estudiolive.model.newId
import com.luizpaulo.estudiolive.model.asV
import com.luizpaulo.estudiolive.model.adaptedTo
import java.util.concurrent.CopyOnWriteArrayList

/** Estado das cenas (sempre usado na thread principal). */
object Studio {
    private lateinit var storeH: SceneStore
    private lateinit var storeV: SceneStore
    /** Cenas do formato em edição (horizontal e vertical são independentes). */
    private val store: SceneStore get() = if (editV) storeV else storeH
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    var selectedId: String? = null
        private set

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    var engine: Engine? = null
        set(v) {
            field = v
            v?.onVideoEnd = { l ->
                // Vídeo de abertura/encerramento terminou: vai para a próxima cena, se configurado.
                if (l.onEnd == "next") main.post {
                    val st = if (storeV.scenes.any { sc -> sc.layers.any { it.id == l.id } }) storeV else storeH
                    if (st.scenes.size > 1) { st.current = (st.current + 1) % st.scenes.size; if (st === store) selectedId = null; commit() }
                }
            }
            push(sources = true)
        }

    // ---------- Elementos temporários ----------

    /** Atalhos da cena atual (nomes dos grupos de elementos temporários). */
    fun groups(): List<String> = current().layers.filter { it.temp && it.group.isNotBlank() }.map { it.group }.distinct()

    /** Dispara um elemento: entra, fica o tempo programado e sai. Cronômetro temporário conta e some no zero. */
    /** O elemento e suas cópias ligadas nos dois formatos (aparecem juntos). */
    private fun linked(l: Layer): List<Layer> {
        if (!::storeH.isInitialized || !both) return listOf(l)
        val k = l.linkKey
        val all = (storeH.scenes[storeH.current].layers + storeV.scenes[storeV.current].layers).filter { it.linkKey == k }
        return if (all.isEmpty()) listOf(l) else all
    }

    fun show(l: Layer) {
        val e = engine ?: return
        if (l.type == SourceType.TIMER && l.timerMode == "down") {
            com.luizpaulo.estudiolive.engine.Timers.reset(l.linkKey)
            com.luizpaulo.estudiolive.engine.Timers.start(l.linkKey)
            for (x in linked(l)) e.showTemp(x.id, 0f) // fica até zerar (o motor tira da tela no fim)
        } else {
            for (x in linked(l)) e.showTemp(x.id, l.duration)
        }
    }

    /** Esconde o elemento. Contagem rápida zera e volta ao tempo original. */
    fun hide(l: Layer) {
        for (x in linked(l)) engine?.hideTemp(x.id)
        if (l.type == SourceType.TIMER && l.timerMode == "down") com.luizpaulo.estudiolive.engine.Timers.reset(l.linkKey)
    }

    fun isShowing(l: Layer) = engine?.isTempShowing(l.id) == true

    /** Mostra se está fora, esconde se está na tela. */
    fun toggle(l: Layer) = if (isShowing(l)) hide(l) else show(l)

    /** Elementos de um atalho. */
    fun groupLayers(group: String) = current().layers.filter { it.temp && it.group == group }

    fun isGroupShowing(group: String) = groupLayers(group).any { isShowing(it) }

    /** Atalho: se algum está na tela, esconde todos; senão, mostra todos de uma vez. */
    fun trigger(group: String) {
        val ls = groupLayers(group)
        if (ls.any { isShowing(it) }) ls.forEach { hide(it) } else ls.forEach { show(it) }
    }

    /** Elementos temporários sem atalho (aparecem individualmente nos controles). */
    fun loneTemps() = current().layers.filter { it.temp && it.group.isBlank() }

    fun init(ctx: Context) {
        if (::storeH.isInitialized) return
        val app = ctx.applicationContext
        storeH = SceneStore(app)
        // Primeira vez: o vertical começa como cópia adaptada do horizontal; depois cada um segue o seu caminho.
        storeV = SceneStore(app, "scenes_v.json") {
            storeH.scenes.map { sc ->
                sc.copy(id = newId(), layers = sc.layers.map { l ->
                    l.asV().copy(id = newId(), link = l.linkKey, vx = -1f, vy = -1f, vw = -1f, vh = -1f, vVisible = true)
                })
            } to storeH.current
        }
        // Liga as cópias antigas (sem ligação) ao elemento equivalente do horizontal
        var changed = false
        for (i in storeV.scenes.indices) {
            val h = storeH.scenes.getOrNull(i) ?: continue
            val used = HashSet<String>()
            val list = storeV.scenes[i].layers.map { v ->
                if (v.link.isNotEmpty()) return@map v
                val m = h.layers.firstOrNull { it.id !in used && it.type == v.type && it.name == v.name && it.param == v.param && it.text == v.text }
                if (m == null) v else { used += m.id; changed = true; v.copy(link = m.linkKey) }
            }
            storeV.scenes[i] = storeV.scenes[i].copy(layers = list)
        }
        if (changed) storeV.save()
    }

    val scenes: List<Scene> get() = store.scenes
    val currentIndex get() = store.current
    fun current(): Scene = store.scenes[store.current]
    fun allLayers(): List<Layer> = storeH.scenes.flatMap { it.layers } + storeV.scenes.flatMap { it.layers }
    /**
     * Formato em edição: falso = horizontal, verdadeiro = vertical.
     * Tudo que mexe em posição/tamanho/"aparece" passa a valer só para esse formato;
     * o resto (texto, cor, corte, chroma…) é o mesmo nos dois.
     */
    var editV = false
        set(v) {
            if (field == v) return
            field = v
            selectedId = null
            engine?.editV = v
            if (::storeH.isInitialized) commit(save = false)
        }

    /** (Compatibilidade) Cada formato tem as próprias camadas: a visão é a própria camada. */
    fun view(l: Layer): Layer = l
    fun viewLayers(): List<Layer> = current().layers

    fun selected(): Layer? = current().layers.firstOrNull { it.id == selectedId }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    fun select(id: String?) {
        if (id == selectedId) return
        selectedId = id
        commit(save = false)
    }

    fun selectScene(i: Int) {
        if (i !in store.scenes.indices) return
        store.current = i
        selectedId = null
        commit()
    }

    fun addScene() {
        val name = "Cena ${store.scenes.size + 1}"
        store.scenes += Scene(name = name)
        store.current = store.scenes.size - 1
        // A nova cena também aparece no outro formato (depois cada uma é editada à parte)
        val other = if (editV) storeH else storeV
        other.scenes += Scene(name = name)
        selectedId = null
        commit()
    }

    fun duplicateScene(i: Int) {
        val s = store.scenes[i]
        store.scenes.add(i + 1, s.copy(id = newId(), name = s.name + " (cópia)", layers = s.layers.map { it.copy(id = newId()) }))
        store.current = i + 1
        commit()
    }

    fun renameScene(i: Int, name: String) {
        store.scenes[i] = store.scenes[i].copy(name = name)
        commit()
    }

    fun deleteScene(i: Int): Boolean {
        if (store.scenes.size <= 1) return false
        store.scenes.removeAt(i)
        store.current = store.current.coerceIn(0, store.scenes.size - 1)
        selectedId = null
        commit(sources = true)
        return true
    }

    private fun setLayers(list: List<Layer>) {
        store.scenes[store.current] = current().copy(layers = list)
    }

    /**
     * Adiciona o elemento no formato em edição e uma cópia equivalente no outro formato
     * (mesma proporção, posição correspondente). Depois de adicionado, cada um é editado à parte.
     */
    fun addLayer(l: Layer, atBottom: Boolean = false) {
        setLayers(if (atBottom) listOf(l) + current().layers else current().layers + l)
        addToOther(l, atBottom)
        selectedId = l.id
        commit(sources = true)
    }

    private fun addToOther(l: Layer, atBottom: Boolean) {
        val other = if (editV) storeH else storeV
        val c = l.adaptedTo(!editV)
        val sc = other.scenes[other.current]
        other.scenes[other.current] = sc.copy(layers = if (atBottom) listOf(c) + sc.layers else sc.layers + c)
    }

    /** Troca o arquivo de um elemento em todas as cenas dos dois formatos (cópia salva no app). */
    fun replaceParam(old: String, new: String) {
        if (!::storeH.isInitialized) return
        for (st in listOf(storeH, storeV)) for (i in st.scenes.indices) {
            val sc = st.scenes[i]
            if (sc.layers.none { it.param == old }) continue
            st.scenes[i] = sc.copy(layers = sc.layers.map { if (it.param == old) it.copy(param = new) else it })
        }
        commit(sources = true)
    }

    /** "Reaproveitar": copia o elemento para a cena atual do outro formato. */
    fun reuseInOther(id: String) {
        val l = current().layers.firstOrNull { it.id == id } ?: return
        addToOther(l, atBottom = l.w >= 0.97f && l.h >= 0.97f)
        commit(sources = true)
    }

    fun updateLayer(id: String, save: Boolean = true, notify: Boolean = true, sources: Boolean = false, f: (Layer) -> Layer) {
        setLayers(current().layers.map { if (it.id == id) f(it) else it })
        commit(save, sources, notify)
    }

    /** Muda a camada num formato específico (sem depender do formato em edição). */
    /**
     * Controlar os dois formatos ao mesmo tempo (popup no modo "os dois"): trocar de cena,
     * mostrar/esconder elementos e camadas, mexer na webcam valem para os dois.
     */
    var both = false
        set(v) { if (field != v) { field = v; listeners.forEach { it() } } }

    /** Mesma cena (pela posição) nos dois formatos. */
    fun selectSceneBoth(i: Int) {
        if (i !in store.scenes.indices) return
        // Se o outro formato ainda não tem essa cena, cria (vazia, com o mesmo nome)
        val other = if (editV) storeH else storeV
        while (other.scenes.size <= i) other.scenes += Scene(name = store.scenes[other.scenes.size].name)
        storeH.current = i
        storeV.current = i
        selectedId = null
        commit()
    }

    /** O equivalente do elemento no outro formato (cópia ligada). */
    fun linkedIn(vertical: Boolean, l: Layer): Layer? = layersOf(vertical).firstOrNull { it.linkKey == l.linkKey && it.id != l.id }

    /** Muda o elemento e, no modo "os dois", também a cópia dele no outro formato. */
    fun updateLinked(id: String, f: (Layer) -> Layer) {
        val l = current().layers.firstOrNull { it.id == id } ?: return
        updateLayer(id, f = f)
        if (both) linkedIn(!editV, l)?.let { updateLayerFor(it.id, !editV, f = f) }
    }

    fun updateLayerFor(id: String, vertical: Boolean, save: Boolean = true, notify: Boolean = true, f: (Layer) -> Layer) {
        val st = if (vertical) storeV else storeH
        val i = st.scenes.indexOfFirst { sc -> sc.layers.any { it.id == id } }
        if (i < 0) return
        st.scenes[i] = st.scenes[i].copy(layers = st.scenes[i].layers.map { if (it.id == id) f(it) else it })
        commit(save, notify = notify)
    }

    /** Camadas da cena atual de um formato. */
    fun layersOf(vertical: Boolean): List<Layer> = (if (vertical) storeV else storeH).let { it.scenes[it.current].layers }

    fun removeLayer(id: String) {
        setLayers(current().layers.filterNot { it.id == id })
        if (selectedId == id) selectedId = null
        commit(sources = true)
    }

    /** dir = +1 sobe (fica por cima), -1 desce. */
    fun moveLayer(id: String, dir: Int) {
        val list = current().layers.toMutableList()
        val i = list.indexOfFirst { it.id == id }
        val j = i + dir
        if (i < 0 || j !in list.indices) return
        val t = list[i]; list[i] = list[j]; list[j] = t
        setLayers(list)
        commit()
    }

    /** Leva a camada para o topo (por cima de tudo) ou para o fundo (atrás de tudo). */
    fun moveLayerTo(id: String, top: Boolean) {
        val list = current().layers.toMutableList()
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return
        val l = list.removeAt(i)
        if (top) list.add(l) else list.add(0, l)
        setLayers(list)
        commit()
    }

    fun hitTest(x: Float, y: Float): Layer? = viewLayers().lastOrNull { it.visible && it.contains(x, y) }

    fun save() = commit()

    private fun commit(save: Boolean = true, sources: Boolean = false, notify: Boolean = true) {
        if (save) { storeH.save(); storeV.save() }
        push(sources)
        if (notify) listeners.forEach { it() }
    }

    private fun push(sources: Boolean) {
        val e = engine ?: return
        if (!::storeH.isInitialized) return
        e.editV = editV
        e.sceneKey = storeH.scenes[storeH.current].id
        e.sceneKeyV = storeV.scenes[storeV.current].id
        e.program = storeH.scenes[storeH.current].layers
        e.programV = storeV.scenes[storeV.current].layers
        e.selectedId = selectedId
        if (sources) e.syncSources(allLayers())
    }
}
