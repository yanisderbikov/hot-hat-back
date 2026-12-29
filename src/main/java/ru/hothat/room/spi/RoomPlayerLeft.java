package ru.hothat.room.spi;

/** Отменяет незавершённую запись в той же транзакции, что и выход из комнаты. */
public record RoomPlayerLeft(String roomId, String uid) {}
