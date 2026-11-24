/* Include the app's engine to exercise its internal WAL reader directly. */
#include "../Wallet/Sources/Encryption/sqlite3.c"

static int wal_page_size;

static int read_frame(sqlite3_file *file, void *buffer, int size, sqlite3_int64 offset) {
  if (offset != walFrameOffset(2, wal_page_size) + WAL_FRAME_HDRSIZE) {
    return SQLITE_IOERR_READ;
  }
  memset(buffer, 0x42, size);
  return SQLITE_OK;
}

static int check_read(int page_size, int output_size) {
  sqlite3_io_methods methods = {.iVersion = 1, .xRead = read_frame};
  sqlite3_file file = {.pMethods = &methods};
  Wal wal = {0};
  unsigned char output[65536 + 16];
  int copied = page_size < output_size ? page_size : output_size;

  wal_page_size = page_size;
  wal.pWalFd = &file;
  wal.hdr.szPage = page_size == 65536 ? 1 : page_size;
  memset(output, 0xa5, sizeof(output));
  if (sqlite3WalReadFrame(&wal, 2, output_size, output) != SQLITE_OK) return 1;

  for (int i = 0; i < output_size + 16; ++i) {
    unsigned char expected = i < copied ? 0x42 : i < output_size ? 0 : 0xa5;
    if (output[i] != expected) {
      fprintf(stderr, "WAL page %d -> output %d: byte %d is %02x, expected %02x\n",
              page_size, output_size, i, output[i], expected);
      return 1;
    }
  }
  return 0;
}

int main(void) {
  if (check_read(512, 4096) || check_read(4096, 4096)
      || check_read(4096, 512) || check_read(65536, 65536)
      || check_read(65536, 4096)) return 1;
  puts("SQLCipher WAL page contents, zero initialization, and buffer bounds: passed");
  return 0;
}
