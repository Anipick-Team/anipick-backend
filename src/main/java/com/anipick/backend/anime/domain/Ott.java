package com.anipick.backend.anime.domain;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public enum Ott {
    NETFLIX(1, "netflix"),
    LAFTEL(2, "laftel"),
    DISNEYPLUS(3, "disneyplus"),
    CRUNCHYROLL(4, "crunchyroll"),
    COUPANGPLAY(5, "coupangplay"),
    WATCHA(6, "watcha"),
    WAVVE(7, "wavve"),
    TVING(8, "tving");

    private final int order;
    private final String domain;
}
