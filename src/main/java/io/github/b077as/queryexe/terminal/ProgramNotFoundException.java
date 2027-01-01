package io.github.b077as.queryexe.terminal;

import lombok.Getter;

/** A client that is not installed, or not where QueryExe looks. The page offers to choose its file. */
@Getter
public class ProgramNotFoundException extends IllegalStateException {

    private String program;

    public ProgramNotFoundException(String program) {
        super(program + " was not found on this computer.");
        this.program = program;
    }
}
