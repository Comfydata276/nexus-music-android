package org.medianexus.music.downloads

/** Immutable ordered index. An edit copies the path to its row and shares the rest. */
internal class RankedTree<K : Comparable<K>, V : Any> private constructor(private val root: Node<K, V>?) {
    constructor() : this(null)

    private class Node<K : Comparable<K>, V : Any>(
        val key: K,
        val value: V,
        val left: Node<K, V>?,
        val right: Node<K, V>?,
    ) {
        val size: Int = 1 + (left?.size ?: 0) + (right?.size ?: 0)
        private val valueHash = value.hashCode()
        val fingerprint: Int = valueHash + (left?.fingerprint ?: 0) + (right?.fingerprint ?: 0)
        val factor: Int = (left?.factor ?: 1) * 31 * (right?.factor ?: 1)
        val sequenceHash: Int = ((left?.sequenceHash ?: 0) * 31 + valueHash) * (right?.factor ?: 1) + (right?.sequenceHash ?: 0)
        val height: Int = 1 + maxOf(left?.height ?: 0, right?.height ?: 0)

        fun with(left: Node<K, V>? = this.left, right: Node<K, V>? = this.right) =
            if (left === this.left && right === this.right) this else Node(key, value, left, right)

        private fun leftward(): Node<K, V> {
            val next = checkNotNull(right)
            return next.with(left = with(right = next.left))
        }

        private fun rightward(): Node<K, V> {
            val next = checkNotNull(left)
            return next.with(right = with(left = next.right))
        }

        fun balanced(): Node<K, V> {
            val lean = (left?.height ?: 0) - (right?.height ?: 0)
            if (lean > 1) {
                val high = checkNotNull(left)
                return if ((high.right?.height ?: 0) > (high.left?.height ?: 0)) {
                    with(left = high.leftward()).rightward()
                } else rightward()
            }
            if (lean < -1) {
                val high = checkNotNull(right)
                return if ((high.left?.height ?: 0) > (high.right?.height ?: 0)) {
                    with(right = high.rightward()).leftward()
                } else leftward()
            }
            return this
        }

        fun put(key: K, value: V): Node<K, V> {
            val side = key.compareTo(this.key)
            return when {
                side < 0 -> with(left = left?.put(key, value) ?: Node(key, value, null, null)).balanced()
                side > 0 -> with(right = right?.put(key, value) ?: Node(key, value, null, null)).balanced()
                value == this.value -> this
                else -> Node(key, value, left, right)
            }
        }

        fun remove(key: K): Node<K, V>? {
            val side = key.compareTo(this.key)
            return when {
                side < 0 -> with(left = left?.remove(key)).balanced()
                side > 0 -> with(right = right?.remove(key)).balanced()
                left == null -> right
                right == null -> left
                else -> {
                    val next = right.first()
                    Node(next.key, next.value, left, right.remove(next.key)).balanced()
                }
            }
        }

        fun first(): Node<K, V> = left?.first() ?: this

        fun equalRows(other: Node<*, *>?): Boolean {
            if (this === other) return true
            return other != null && size == other.size && key == other.key && value == other.value &&
                (left?.equalRows(other.left) ?: (other.left == null)) &&
                (right?.equalRows(other.right) ?: (other.right == null))
        }
    }

    companion object {
        fun <K : Comparable<K>, V : Any> fromSorted(entries: List<Pair<K, V>>): RankedTree<K, V> {
            fun build(from: Int, end: Int): Node<K, V>? {
                if (from == end) return null
                val middle = (from + end) ushr 1
                val (key, value) = entries[middle]
                return Node(key, value, build(from, middle), build(middle + 1, end))
            }
            return RankedTree(build(0, entries.size))
        }
    }

    val size: Int get() = root?.size ?: 0
    val fingerprint: Int get() = root?.fingerprint ?: 0
    val listHash: Int get() = (root?.factor ?: 1) + (root?.sequenceHash ?: 0)

    operator fun get(key: K): V? {
        var node = root
        while (node != null) {
            val side = key.compareTo(node.key)
            if (side == 0) return node.value
            node = if (side < 0) node.left else node.right
        }
        return null
    }

    fun put(key: K, value: V): RankedTree<K, V> {
        val next = root?.put(key, value) ?: Node(key, value, null, null)
        return if (next === root) this else RankedTree(next)
    }

    fun remove(key: K): RankedTree<K, V> {
        val next = root?.remove(key)
        return if (next === root) this else RankedTree(next)
    }

    fun at(index: Int): V {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Index $index, size $size")
        var offset = index
        var node = checkNotNull(root)
        while (true) {
            val left = node.left?.size ?: 0
            if (offset == left) return node.value
            if (offset < left) node = checkNotNull(node.left)
            else {
                offset -= left + 1
                node = checkNotNull(node.right)
            }
        }
    }

    fun rows(reverse: Boolean = false): Iterator<V> = object : Iterator<V> {
        private val path = ArrayDeque<Node<K, V>>()

        init { descend(root) }

        private fun descend(node: Node<K, V>?) {
            var next = node
            while (next != null) {
                path.addLast(next)
                next = if (reverse) next.right else next.left
            }
        }

        override fun hasNext(): Boolean = path.isNotEmpty()

        override fun next(): V {
            if (path.isEmpty()) throw NoSuchElementException()
            val node = path.removeLast()
            descend(if (reverse) node.left else node.right)
            return node.value
        }
    }

    fun asList(): List<V> = Rows(this)

    private class Rows<K : Comparable<K>, V : Any>(private val tree: RankedTree<K, V>) : AbstractList<V>() {
        override val size: Int get() = tree.size
        override fun get(index: Int): V = tree.at(index)
        override fun iterator(): Iterator<V> = tree.rows()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other is Rows<*, *>) {
                if (tree === other.tree) return true
                if (hashCode() != other.hashCode()) return false
                if (tree.sameRows(other.tree)) return true
            }
            return super.equals(other)
        }

        override fun hashCode(): Int = tree.listHash
    }

    /** True when the shapes match and all rows match. Other equal sequences may differ in shape. */
    fun sameRows(other: RankedTree<*, *>): Boolean =
        root?.equalRows(other.root) ?: (other.root == null)
}

internal interface SongRows<T> {
    fun forId(id: String): T?
}

/** The catalogue's insertion order with direct lookup by song ID. */
internal class SongMap<V : Any> private constructor(
    private val byId: RankedTree<String, OrderedEntry<V>>,
    private val ordered: RankedTree<Long, OrderedEntry<V>>,
    private val nextOrder: Long,
    private val orderSpace: Any,
) : AbstractMap<String, V>() {
    constructor() : this(RankedTree(), RankedTree(), 0, Any())

    companion object {
        fun <V : Any> from(entries: Map<String, V>): SongMap<V> {
            val ordered = entries.entries.mapIndexed { index, (id, value) -> OrderedEntry(id, value, index.toLong()) }
            val byId = RankedTree.fromSorted(ordered.sortedBy { it.key }.map { it.key to it })
            val byPlace = RankedTree.fromSorted(ordered.map { it.order to it })
            return SongMap(byId, byPlace, ordered.size.toLong(), Any())
        }
    }

    private data class OrderedEntry<V>(
        override val key: String,
        override val value: V,
        val order: Long,
    ) : Map.Entry<String, V> {
        override fun equals(other: Any?) = other is Map.Entry<*, *> && other.key == key && other.value == value
        override fun hashCode() = key.hashCode() xor value.hashCode()
    }

    override val entries: Set<Map.Entry<String, V>> = object : AbstractSet<Map.Entry<String, V>>() {
        override val size: Int get() = this@SongMap.size
        override fun iterator(): Iterator<Map.Entry<String, V>> = ordered.rows()
        override fun contains(element: Map.Entry<String, V>): Boolean = byId[element.key]?.value == element.value
    }

    override val size: Int get() = byId.size
    override fun get(key: String): V? = byId[key]?.value
    override fun containsKey(key: String) = byId[key] != null
    fun orderOf(id: String): Long? = byId[id]?.order

    /** Positions from another version can be compared only within the same map history. */
    fun sharesPositionsWith(other: SongMap<*>): Boolean = orderSpace === other.orderSpace

    fun put(id: String, value: V): SongMap<V> {
        val was = byId[id]
        if (was?.value == value) return this
        val position = was?.order ?: nextOrder
        val entry = OrderedEntry(id, value, position)
        val after = if (was == null) nextOrder + 1 else nextOrder
        return SongMap(byId.put(id, entry), ordered.put(position, entry), after, orderSpace)
    }

    fun remove(id: String): SongMap<V> {
        val was = byId[id] ?: return this
        return SongMap(byId.remove(id), ordered.remove(was.order), nextOrder, orderSpace)
    }

    val reversedValues: List<V> = object : AbstractList<V>(), SongRows<V> {
        override fun forId(id: String): V? = byId[id]?.value
        override val size: Int get() = ordered.size
        override fun get(index: Int): V = ordered.at(size - index - 1).value
        override fun iterator(): Iterator<V> = ordered.rows(reverse = true).let { rows ->
            object : Iterator<V> {
                override fun hasNext() = rows.hasNext()
                override fun next() = rows.next().value
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other is SongMap<*>) {
            if (hashCode() != other.hashCode()) return false
            if (byId.sameRows(other.byId)) return true
        }
        return super.equals(other)
    }

    override fun hashCode(): Int = byId.fingerprint
}
