package ru.hothat.game.api.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;

/** Ordered click IDs, not client-calculated points or a client-provided bag. */
public record WordBatchRequestDTO(
    @NotBlank @Pattern(regexp="^turn_[a-f0-9]{16}$") String turnId,
    @NotEmpty @Size(max=64) List<@NotNull @Valid Action> actions
) {
    public record Action(
        @NotBlank @Pattern(regexp="^[A-Za-z0-9_-]{6,80}$") String wordId,
        @NotBlank @Size(max=1024) String expectedWord,
        @NotNull Boolean guessing
    ) {}
}
