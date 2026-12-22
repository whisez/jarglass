# Watches one process tree at a time and reports what it used. One JSON line in, one JSON line out:
#   {"pid":1234,"limitMs":300000}  ->  {"ram":512.3,"commit":801.0,"cpuMs":9120,"processes":2,"timeout":false}
# ram:    highest sum of working sets of all processes in the tree (MB, sampled every 50 ms)
# commit: highest memory the tree had reserved with Windows (MB, exact, counted by the job object)
$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Threading;

public static class Olc {
    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern IntPtr CreateJobObject(IntPtr security, string name);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr OpenProcess(uint access, bool inherit, int pid);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool QueryInformationJobObject(IntPtr job, int kind, IntPtr data, int size, IntPtr returned);
    [DllImport("kernel32.dll")] static extern bool TerminateJobObject(IntPtr job, uint code);
    [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr handle);
    [DllImport("psapi.dll", SetLastError = true)] static extern bool GetProcessMemoryInfo(IntPtr process, out Memory memory, int size);

    [StructLayout(LayoutKind.Sequential)]
    struct Memory { public uint Size, PageFaults; public UIntPtr PeakWorkingSet, WorkingSet, A, B, C, D, Pagefile, PeakPagefile; }

    const int Accounting = 1, ProcessList = 3, ExtendedLimits = 9;

    public static string Measure(int pid, long limitMs) {
        IntPtr job = CreateJobObject(IntPtr.Zero, null);
        IntPtr buffer = Marshal.AllocHGlobal(8192);
        var open = new Dictionary<int, IntPtr>();
        try {
            IntPtr root = OpenProcess(0x1F0FFF, false, pid);
            if (root == IntPtr.Zero || !AssignProcessToJobObject(job, root)) return "{\"error\":\"" + Marshal.GetLastWin32Error() + "\"}";
            open[pid] = root;
            var clock = Stopwatch.StartNew();
            long highest = 0;
            bool timeout = false;
            while (true) {
                int count = 0;
                if (QueryInformationJobObject(job, ProcessList, buffer, 8192, IntPtr.Zero)) count = Marshal.ReadInt32(buffer, 4);
                if (count == 0) break;
                long sum = 0;
                for (int i = 0; i < count; i++) {
                    int id = (int)(long)Marshal.ReadIntPtr(buffer, 8 + i * IntPtr.Size);
                    IntPtr handle;
                    if (!open.TryGetValue(id, out handle)) open[id] = handle = OpenProcess(0x0410, false, id);
                    Memory m;
                    if (handle != IntPtr.Zero && GetProcessMemoryInfo(handle, out m, Marshal.SizeOf(typeof(Memory)))) sum += (long)m.WorkingSet;
                }
                if (sum > highest) highest = sum;
                if (clock.ElapsedMilliseconds > limitMs && !timeout) { timeout = true; TerminateJobObject(job, 1); }
                Thread.Sleep(50);
            }
            // a single process knows its own peak exactly, also between two samples
            foreach (IntPtr handle in open.Values) {
                Memory m;
                if (handle != IntPtr.Zero && GetProcessMemoryInfo(handle, out m, Marshal.SizeOf(typeof(Memory))) && (long)m.PeakWorkingSet > highest) highest = (long)m.PeakWorkingSet;
            }
            QueryInformationJobObject(job, Accounting, buffer, 48, IntPtr.Zero);
            long cpu = (Marshal.ReadInt64(buffer, 0) + Marshal.ReadInt64(buffer, 8)) / 10000;
            int processes = Marshal.ReadInt32(buffer, 36);
            QueryInformationJobObject(job, ExtendedLimits, buffer, 144, IntPtr.Zero);
            long commit = Marshal.ReadInt64(buffer, 136);
            return string.Format(CultureInfo.InvariantCulture, "{{\"ram\":{0:0.0},\"commit\":{1:0.0},\"cpuMs\":{2},\"processes\":{3},\"timeout\":{4}}}",
                highest / 1048576.0, commit / 1048576.0, cpu, processes, timeout ? "true" : "false");
        } finally {
            foreach (IntPtr handle in open.Values) if (handle != IntPtr.Zero) CloseHandle(handle);
            Marshal.FreeHGlobal(buffer);
            CloseHandle(job);
        }
    }
}
'@
[Console]::Out.WriteLine('{"ready":true}')
while ($null -ne ($line = [Console]::In.ReadLine())) {
    $o = $line | ConvertFrom-Json
    [Console]::Out.WriteLine([Olc]::Measure([int]$o.pid, [long]$o.limitMs))
}
