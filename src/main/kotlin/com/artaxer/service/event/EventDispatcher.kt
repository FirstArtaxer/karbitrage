package com.artaxer.service.event

import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class EventDispatcher {
    private val handlers = mutableMapOf<Class<out BaseEvent>, MutableList<EventHandler<out BaseEvent>>>()

    fun <E : BaseEvent> register(eventClass: Class<E>, handler: EventHandler<E>) {
        handlers.computeIfAbsent(eventClass) { mutableListOf() }
            .add(handler)
    }

    suspend fun <E : BaseEvent> dispatch(event: E) {
        handlers[event::class.java]?.forEach { handler ->
            @Suppress("UNCHECKED_CAST")
            (handler as EventHandler<E>).handle(event)
        }
    }
}

/**
 * Handlers are registered by the Koin module (see `koinModule`), so the dispatcher and the
 * services it calls share one dependency-injection graph and one instance per service.
 */
object AppEvent : KoinComponent {
    val eventDispatcher: EventDispatcher get() = getKoin().get()
}
