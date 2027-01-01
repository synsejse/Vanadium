package com.synsenetwork.vanadium.boundary;

/**
 * A method in compiled code.
 *
 * @param owner with slashes, as in bytecode
 */
record MethodId(String owner, String name, String descriptor) {
    @Override
    public String toString() {
        return this.owner.replace('/', '.') + "." + this.name;
    }
}
