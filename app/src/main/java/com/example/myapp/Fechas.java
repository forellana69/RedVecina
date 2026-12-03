package com.example.myapp;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Formato de fechas para las pantallas (hora local del dispositivo). */
public final class Fechas {

    private Fechas() {
    }

    /**
     * @param milisegundos Marca de tiempo en milisegundos desde 1970.
     * @return Texto del tipo "05/11/2026 10:30".
     */
    public static String fechaHora(long milisegundos) {
        return new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.forLanguageTag("es-CL"))
                .format(new Date(milisegundos));
    }
}
