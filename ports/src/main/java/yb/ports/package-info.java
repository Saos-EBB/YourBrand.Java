/**
 * Gemeinsame Ports und Event-Records der Module.
 *
 * <p>Hier liegen nur Interfaces und Records: die Java-Ports, über die Module miteinander sprechen,
 * und die Event-Typen, die sie sich schicken. Dieses Artefakt hängt von nichts ab außer dem JDK, auch nicht
 * vom Kernel, und der Kernel kennt es nicht. Ein Modul sieht ein anderes Modul nur über diese Typen.
 */
package yb.ports;
