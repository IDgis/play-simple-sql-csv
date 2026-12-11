package controllers;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Connects a producer thread (writing CSV from the database) to Play, which reads
 * the {@link InputStream} and sends it to the client as a chunked response.
 *
 * Unlike {@link java.io.PipedInputStream}, this does not care which threads read
 * and write (Play reads from its thread pool, so the reading thread changes).
 * The queue is bounded, so a slow client slows down the producer instead of
 * letting rows pile up in memory.
 */
final class StreamingPipe {
	private static final byte[] EOF = new byte[0];

	private final BlockingQueue<byte[]> queue;
	private final int chunkSize;

	private volatile boolean readerClosed = false;
	private volatile Throwable failure = null;

	private final OutputStream outputStream;
	private final InputStream inputStream;

	StreamingPipe(int chunkSize, int maxQueuedChunks) {
		if(chunkSize <= 0) throw new IllegalArgumentException("chunkSize must be positive");
		this.chunkSize = chunkSize;
		this.queue = new ArrayBlockingQueue<>(maxQueuedChunks);
		// Created after chunkSize is set: PipeOutputStream sizes its buffer from it.
		this.outputStream = new PipeOutputStream();
		this.inputStream = new PipeInputStream();
	}

	OutputStream getOutputStream() {
		return outputStream;
	}

	InputStream getInputStream() {
		return inputStream;
	}

	/**
	 * Called by the producer when it cannot complete. Everything already flushed
	 * (such as an error line) is still delivered; after that the reader gets an
	 * IOException instead of a normal end of stream, so Play aborts the response
	 * and the client sees a failed download, not a CSV that looks complete.
	 */
	void fail(Throwable t) {
		failure = t;
		try {
			put(EOF);
		} catch(IOException e) {
			// The client is gone: there is nobody left to tell.
		}
	}

	private void put(byte[] chunk) throws IOException {
		try {
			// Re-check regularly so the producer stops when the client goes away.
			while(!queue.offer(chunk, 1, TimeUnit.SECONDS)) {
				if(readerClosed) throw new IOException("client closed the connection");
			}
		} catch(InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("interrupted while writing", e);
		}
	}

	private class PipeOutputStream extends OutputStream {
		private byte[] buffer = new byte[chunkSize];
		private int count = 0;
		private boolean closed = false;

		@Override
		public void write(int b) throws IOException {
			write(new byte[] { (byte) b }, 0, 1);
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			ensureOpen();
			while(len > 0) {
				int n = Math.min(len, buffer.length - count);
				System.arraycopy(b, off, buffer, count, n);
				count += n;
				off += n;
				len -= n;
				if(count == buffer.length) {
					flush();
				}
			}
		}

		@Override
		public void flush() throws IOException {
			ensureOpen();
			if(count > 0) {
				put(Arrays.copyOf(buffer, count));
				count = 0;
			}
		}

		@Override
		public void close() throws IOException {
			if(closed) return;
			try {
				flush();
				put(EOF);
			} finally {
				closed = true;
			}
		}

		private void ensureOpen() throws IOException {
			if(closed) throw new IOException("stream closed");
			if(readerClosed) throw new IOException("client closed the connection");
		}
	}

	private class PipeInputStream extends InputStream {
		private byte[] current = null;
		private int pos = 0;
		private boolean eof = false;

		@Override
		public int read() throws IOException {
			byte[] b = new byte[1];
			int n = read(b, 0, 1);
			return n == -1 ? -1 : b[0] & 0xff;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if(len == 0) return 0;
			if(eof) return endOfStream();

			if(current == null || pos == current.length) {
				try {
					current = queue.take();
					pos = 0;
				} catch(InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IOException("interrupted while reading", e);
				}

				if(current == EOF) {
					eof = true;
					return endOfStream();
				}
			}

			int n = Math.min(len, current.length - pos);
			System.arraycopy(current, pos, b, off, n);
			pos += n;
			return n;
		}

		private int endOfStream() throws IOException {
			if(failure != null) throw new IOException("CSV generation failed", failure);
			return -1;
		}

		@Override
		public void close() {
			readerClosed = true;
			queue.clear();
		}
	}
}
