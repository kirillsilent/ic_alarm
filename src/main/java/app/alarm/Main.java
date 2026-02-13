package app.alarm;

import io.micronaut.runtime.Micronaut;

public final class Main {
    public static void main(String[] args) {
        Micronaut.build(args)
                .mainClass(Main.class)
                .start();
    }
}

