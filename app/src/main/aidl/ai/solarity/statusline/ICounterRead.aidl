package ai.solarity.statusline;

// No caller-supplied command or path and no writable operation. The only argument is a time.
interface ICounterRead {
    void destroy() = 16777114;
    String aggregateCpu() = 1;
    String gpuPercentage() = 2;
    String gpuPair() = 3;
    int version() = 4;
    String kills(long sinceMs) = 5;
}
