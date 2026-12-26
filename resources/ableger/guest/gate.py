"""Passes on what arrives at a port of this machine to a Unix socket, for programs that know proxies by a port."""
import asyncio, os, sys


async def pump(reader, writer):
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
        writer.write_eof()
    except OSError:
        writer.close()


async def passed_on(reader, writer):
    try:
        up_reader, up_writer = await asyncio.open_unix_connection(sys.argv[1])
    except OSError:
        writer.close()
        return
    try:
        await asyncio.gather(pump(reader, up_writer), pump(up_reader, writer))
    finally:
        writer.close(); up_writer.close()


async def main():
    server = await asyncio.start_server(passed_on, "127.0.0.1", int(sys.argv[2]))
    os.dup2(os.open(os.devnull, os.O_WRONLY), 1)      # says that it listens
    await server.serve_forever()

asyncio.run(main())
