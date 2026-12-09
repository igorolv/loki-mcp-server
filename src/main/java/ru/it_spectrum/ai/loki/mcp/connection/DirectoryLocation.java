package ru.it_spectrum.ai.loki.mcp.connection;

/**
 * Where a directory connection reads its files: a local path or a remote path over SSH.
 */
public sealed interface DirectoryLocation permits LocalDirectory, SshDirectory {
}
