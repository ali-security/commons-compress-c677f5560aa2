/*
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.apache.commons.compress.harmony.unpack200;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.jar.JarOutputStream;

import org.apache.commons.compress.harmony.pack200.Pack200Adapter;
import org.apache.commons.compress.harmony.pack200.Pack200Exception;
import org.apache.commons.compress.java.util.jar.Pack200.Unpacker;
import org.apache.commons.compress.utils.BoundedInputStream;
import org.apache.commons.compress.utils.CloseShieldFilterInputStream;
import org.apache.commons.compress.utils.IOUtils;

/**
 * This class provides the binding between the standard Pack200 interface and the internal interface for (un)packing. As
 * this uses generics for the SortedMap, this class must be compiled and run on a Java 1.5 system. However, Java 1.5 is
 * not necessary to use the internal libraries for unpacking.
 */
public class Pack200UnpackerAdapter extends Pack200Adapter implements Unpacker {

    /**
     * A {@link BoundedInputStream} that also passes {@code available()}, {@code mark(int)}, {@code reset()} and
     * {@code close()} on to the wrapped stream, restoring the number of remaining bytes on {@code reset()}.
     */
    private static final class MarkableBoundedInputStream extends BoundedInputStream {

        private final InputStream in;

        private long remaining;

        private long markedRemaining;

        MarkableBoundedInputStream(final InputStream in, final long size) {
            super(in, size);
            this.in = in;
            this.remaining = size;
            this.markedRemaining = size;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(in.available(), remaining);
        }

        @Override
        public void close() {
            IOUtils.closeQuietly(in);
        }

        @Override
        public long getBytesRemaining() {
            return remaining;
        }

        @Override
        public synchronized void mark(final int readlimit) {
            in.mark(readlimit);
            markedRemaining = remaining;
        }

        @Override
        public boolean markSupported() {
            return in.markSupported();
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            final int b = in.read();
            if (b != -1) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(final byte[] b, final int off, final int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (remaining <= 0) {
                return -1;
            }
            final int bytesRead = in.read(b, off, (int) Math.min(len, remaining));
            if (bytesRead > 0) {
                remaining -= bytesRead;
            }
            return bytesRead;
        }

        @Override
        public synchronized void reset() throws IOException {
            in.reset();
            remaining = markedRemaining;
        }

        @Override
        public long skip(final long n) throws IOException {
            if (n <= 0) {
                return 0;
            }
            final long skipped = in.skip(Math.min(remaining, n));
            if (skipped > 0) {
                remaining -= skipped;
            }
            return skipped;
        }
    }

    /**
     * Creates a new BoundedInputStream reading from the given stream, bound by the number of bytes left in it when
     * that number can be determined, such as for a file. A stream that is already a BoundedInputStream is returned
     * as is.
     *
     * @param inputStream the stream to read from.
     * @return a BoundedInputStream reading from the given stream.
     */
    static BoundedInputStream newBoundedInputStream(final InputStream inputStream) {
        if (inputStream instanceof BoundedInputStream) {
            return (BoundedInputStream) inputStream;
        }
        return newBoundedInputStream(inputStream, remaining(inputStream));
    }

    /**
     * Creates a new BoundedInputStream reading at most {@code size} bytes from the given stream.
     *
     * @param inputStream the stream to read from.
     * @param size the number of bytes left in the given stream, or a negative value if unknown.
     * @return a new BoundedInputStream.
     */
    static BoundedInputStream newBoundedInputStream(final InputStream inputStream, final long size) {
        return new MarkableBoundedInputStream(inputStream, size < 0 ? Long.MAX_VALUE : size);
    }

    /**
     * Gets the number of bytes left in the given stream without reading from it, or -1 if it cannot be determined.
     */
    private static long remaining(final InputStream inputStream) {
        try {
            if (inputStream instanceof BoundedInputStream) {
                return ((BoundedInputStream) inputStream).getBytesRemaining();
            }
            if (inputStream instanceof FileInputStream) {
                final FileChannel channel = ((FileInputStream) inputStream).getChannel();
                final long size = channel.size();
                // Pipes and devices report no size
                return size > 0 ? Math.max(0, size - channel.position()) : -1;
            }
            if (inputStream instanceof CloseShieldFilterInputStream) {
                return remaining(unwrap((FilterInputStream) inputStream));
            }
            if (inputStream != null && inputStream.getClass() == BufferedInputStream.class) {
                final InputStream in = unwrap((FilterInputStream) inputStream);
                final long remaining = remaining(in);
                final int available = inputStream.available();
                if (remaining >= 0 && available < Integer.MAX_VALUE) {
                    // Add the bytes already buffered
                    return remaining + available - in.available();
                }
            }
        } catch (final IOException e) {
            // Unknown
        }
        return -1;
    }

    /**
     * Unwraps the given FilterInputStream to return its wrapped InputStream.
     *
     * @param filterInputStream The FilterInputStream to unwrap.
     * @return The wrapped InputStream, or null if it cannot be accessed.
     */
    static InputStream unwrap(final FilterInputStream filterInputStream) {
        try {
            final Field field = FilterInputStream.class.getDeclaredField("in");
            field.setAccessible(true);
            return (InputStream) field.get(filterInputStream);
        } catch (final ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /*
     * (non-Javadoc)
     *
     * @see org.apache.commons.compress.java.util.jar.Pack200.Unpacker#unpack(java.io.InputStream,
     * java.util.jar.JarOutputStream)
     */
    @Override
    public void unpack(final InputStream in, final JarOutputStream out) throws IOException {
        if (in == null || out == null) {
            throw new IllegalArgumentException("Must specify both input and output streams");
        }
        completed(0);
        try {
            new Archive(in, out).unpack();
        } catch (final Pack200Exception e) {
            throw new IOException("Failed to unpack Jar:" + e);
        }
        completed(1);
    }

    /*
     * (non-Javadoc)
     *
     * @see org.apache.commons.compress.java.util.jar.Pack200.Unpacker#unpack(java.io.File,
     * java.util.jar.JarOutputStream)
     */
    @Override
    public void unpack(final File file, final JarOutputStream out) throws IOException {
        if (file == null || out == null) {
            throw new IllegalArgumentException("Must specify both input and output streams");
        }
        final int size = (int) file.length();
        final int bufferSize = size > 0 && size < DEFAULT_BUFFER_SIZE ? size : DEFAULT_BUFFER_SIZE;
        try (final InputStream in = newBoundedInputStream(
            new BufferedInputStream(Files.newInputStream(file.toPath()), bufferSize), file.isFile() ? file.length() : -1)) {
            unpack(in, out);
        }
    }
}
